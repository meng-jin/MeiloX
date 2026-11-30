package dev.lanmusic.app.embedded

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.net.Proxy
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LocalEndpoint(val baseUrl: String, val secret: String, val variant: ApiVariant = ApiVariant.LITE)

/** 每个应用进程每种变体各持有一个绑定，健康连接跨请求复用。 */
/** 内置运行时的对外状态，供设置页展示。 */
data class RuntimeStatus(
    val state: RuntimeState,
    val variant: ApiVariant,
    val baseUrl: String? = null,
)

enum class RuntimeState { STOPPED, RUNNING, FAILED }

object EmbeddedApi {
    private val mutex = Mutex()
    private val portLock = Any()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: MutableMap<ApiVariant, Connection> = HashMap()
    @Volatile private var rebindAfter = 0L
    private const val HEALTH_TTL_MS = 5000L

    internal fun serviceClass(variant: ApiVariant): Class<out android.app.Service> = when (variant) {
        ApiVariant.LITE -> KugouLiteRuntimeService::class.java
        ApiVariant.STANDARD -> KugouStandardRuntimeService::class.java
    }

    fun defaultBaseUrl(context: Context, variant: ApiVariant): String = synchronized(portLock) {
        val prefs = context.applicationContext.getSharedPreferences("embedded_runtime_v1", Context.MODE_PRIVATE)
        var port = prefs.getInt("port_${variant.name}", 0)
        if (port !in 20000..60000) {
            port = SecureRandom().nextInt(40001) + 20000
            if (!prefs.edit().putInt("port_${variant.name}", port).commit()) {
                throw IOException("无法保存内置 API 端口，请检查应用存储空间")
            }
        }
        "http://127.0.0.1:$port"
    }

    private class LocalPortBusyException : IOException("内置 API 端口被占用")

    suspend fun endpoint(context: Context, variant: ApiVariant = ApiVariant.LITE): LocalEndpoint = mutex.withLock {
        KugouLog.i("EMBED", "endpoint() ${variant.name}")
        val app = context.applicationContext
        repeat(2) { attempt ->
            try {
                return@withLock endpointLocked(app, variant)
            } catch (_: LocalPortBusyException) {
                if (attempt == 1) {
                    throw IOException("内置 API 端口连续被占用，自动更换后仍无法启动，请稍后重试")
                }
                rotatePort(app, variant)
            }
        }
        throw IOException("内置 API 启动失败，请稍后重试")
    }

    private suspend fun endpointLocked(context: Context, variant: ApiVariant): LocalEndpoint {
        val app = context.applicationContext
        val baseUrl = defaultBaseUrl(app, variant)
        val cached = current[variant]
        if (cached != null) {
            val ready = cached.endpoint
            if (ready != null && ready.baseUrl == baseUrl && cached.alive()) {
                if (SystemClock.elapsedRealtime() - cached.checkedAt < HEALTH_TTL_MS) return ready
                try {
                    checkHealth(ready, variant)
                    if (cached.alive() && current[variant] === cached) {
                        cached.checkedAt = SystemClock.elapsedRealtime()
                        return ready
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (healthError: Exception) {
                    KugouLog.w("EMBED", "健康检查失败（缓存）：" + (healthError.message ?: ""))
                }
            }
            discard(cached)
        }
        var connection: Connection? = null
        return try {
            withTimeout(45000) {
                delay((rebindAfter - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                val created = withContext(Dispatchers.Main.immediate) {
                    Connection(app, variant, baseUrl.substringAfterLast(':').toInt()).also { next ->
                        connection = next
                        val map = HashMap(current)
                        map[variant] = next
                        current = map
                        next.bind()
                    }
                }
                val ready = created.ready.await()
                checkHealth(ready, variant)
                if (!created.alive() || current[variant] !== created) throw IOException("内置 API 进程已退出，请重试")
                created.endpoint = ready
                created.checkedAt = SystemClock.elapsedRealtime()
                ready
            }
        } catch (error: Throwable) {
            connection?.let { discard(it) }
            when (error) {
                is TimeoutCancellationException -> {
                    KugouLog.e("EMBED", "启动超时（45s）", error)
                    throw IOException("内置 API 启动超时，请重试")
                }
                is CancellationException -> throw error
                is IOException -> throw error
                else -> throw IOException("无法启动内置 API，请检查运行时安装和设备兼容性")
            }
        }
    }

    private suspend fun rotatePort(context: Context, variant: ApiVariant) = withContext(Dispatchers.IO) {
        synchronized(portLock) {
            val prefs = context.applicationContext.getSharedPreferences("embedded_runtime_v1", Context.MODE_PRIVATE)
            val key = "port_${variant.name}"
            val previous = prefs.getInt(key, 0)
            val random = SecureRandom()
            val loopback = InetAddress.getByName("127.0.0.1")
            repeat(32) {
                val candidate = random.nextInt(40001) + 20000
                if (candidate == previous) return@repeat
                val available = try {
                    ServerSocket().use { socket ->
                        socket.reuseAddress = false
                        socket.bind(InetSocketAddress(loopback, candidate), 1)
                    }
                    true
                } catch (_: IOException) {
                    false
                } catch (_: SecurityException) {
                    throw IOException("系统拒绝探测内置 API 端口，请检查应用网络权限")
                }
                if (available) {
                    if (!prefs.edit().putInt(key, candidate).commit()) {
                        throw IOException("无法保存内置 API 新端口，请检查应用存储空间")
                    }
                    return@synchronized
                }
            }
            throw IOException("无法找到可用的内置 API 本地端口，请关闭占用端口的应用后重试")
        }
    }

    private suspend fun discard(connection: Connection) = withContext(NonCancellable + Dispatchers.Main.immediate) {
        connection.close()
    }

    private class Connection(
        val context: Context,
        val variant: ApiVariant,
        val port: Int,
    ) : ServiceConnection {
        val ready = CompletableDeferred<LocalEndpoint>()
        @Volatile var endpoint: LocalEndpoint? = null
        @Volatile var checkedAt = 0L
        private val closed = AtomicBoolean(false)
        private var bound = false
        @Volatile private var binder: IBinder? = null
        private val death = IBinder.DeathRecipient { EmbeddedApi.main.post { lost("内置 API 进程已退出，请重试") } }
        private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (!closed.get() && !ready.isCompleted) {
                when (message.what) {
                    EmbeddedApiService.MSG_READY -> {
                        val actualPort = message.data.getInt("port", 0)
                        val secret = message.data.getString("secret").orEmpty()
                        if (actualPort != port || !secret.matches(Regex("[A-Za-z0-9_-]{43}"))) {
                            ready.completeExceptionally(IOException("内置 API 返回了无效的连接信息"))
                        } else {
                            ready.complete(LocalEndpoint("http://127.0.0.1:$actualPort", secret, variant))
                        }
                    }
                    EmbeddedApiService.MSG_FAILED -> {
                        if (message.data.getString("code") == EmbeddedApiService.CODE_PORT_IN_USE) {
                            ready.completeExceptionally(LocalPortBusyException())
                        } else {
                            val reason = message.data.getString("message")?.take(160)
                            ready.completeExceptionally(IOException(reason ?: "内置 API 初始化失败，请重试"))
                        }
                    }
                }
            }
            true
        })

        fun bind() {
            try {
                bound = true
                val accepted = context.bindService(
                    Intent(context, EmbeddedApi.serviceClass(variant)), this, Context.BIND_AUTO_CREATE
                )
                if (!accepted) throw IOException("无法绑定内置 API 服务，请检查应用安装")
            } catch (_: SecurityException) {
                throw IOException("内置 API 服务绑定被系统拒绝")
            }
        }

        fun alive() = !closed.get() && binder?.isBinderAlive == true

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (closed.get()) return
            binder = service
            try {
                service.linkToDeath(death, 0)
                Messenger(service).send(Message.obtain(null, EmbeddedApiService.MSG_START).apply {
                    replyTo = replies
                    data = Bundle().apply { putInt("port", port) }
                })
            } catch (_: Exception) {
                lost("内置 API 服务连接中断，请重试")
            }
        }

        override fun onServiceDisconnected(name: ComponentName) = lost("内置 API 进程已退出，请重试")
        override fun onBindingDied(name: ComponentName) = lost("内置 API 服务绑定已失效，请重试")
        override fun onNullBinding(name: ComponentName) = lost("内置 API 服务未返回连接")

        private fun lost(message: String) {
            ready.completeExceptionally(IOException(message))
            close()
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            val map = HashMap(EmbeddedApi.current)
            if (map[variant] === this) map.remove(variant)
            EmbeddedApi.current = map
            endpoint = null
            EmbeddedApi.rebindAfter = maxOf(EmbeddedApi.rebindAfter, SystemClock.elapsedRealtime() + 250)
            ready.completeExceptionally(IOException("内置 API 连接已关闭"))
            binder?.let { service -> runCatching { service.unlinkToDeath(death, 0) } }
            binder = null
            if (bound) {
                bound = false
                runCatching { context.unbindService(this) }
            }
        }
    }

    private val healthClient = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    /** 独立于 SessionStore，绝不携带登录 Cookie。 */
    internal suspend fun checkHealth(endpoint: LocalEndpoint, variant: ApiVariant) {
        val request = Request.Builder().url("${endpoint.baseUrl}/__lanmusic/health")
            .header("X-LanMusic-Key", endpoint.secret).get().build()
        suspendCancellableCoroutine<Unit> { continuation ->
            val call = healthClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(IOException("内置 API 健康检查连接失败，请重试"))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (it.code != 200) throw IOException("内置 API 健康检查失败，请重试")
                            val source = it.body?.source() ?: throw IOException("内置 API 健康响应为空")
                            if (source.request(4097)) throw IOException("内置 API 健康响应过大")
                            val body = JSONObject(source.readUtf8())
                            if (body.opt("ok") != true || body.optString("platform") != variant.platformName ||
                                body.optInt("appid") != variant.appId || body.optInt("protocol") != 1) {
                                throw IOException("内置 API 版本或平台身份校验失败")
                            }
                        }
                        if (continuation.isActive) continuation.resume(Unit)
                    } catch (_: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(IOException("内置 API 健康响应校验失败，请重试"))
                    }
                }
            })
        }
    }

    /** 只读状态：不启动服务，避免设置页打开时意外拉起 Node。 */
    suspend fun status(context: Context, variant: ApiVariant): RuntimeStatus = mutex.withLock {
        val connection = current[variant]
        if (connection == null || !connection.alive()) {
            RuntimeStatus(RuntimeState.STOPPED, variant)
        } else {
            val ready = connection.endpoint
            if (ready == null) {
                RuntimeStatus(RuntimeState.STOPPED, variant)
            } else {
                try {
                    checkHealth(ready, variant)
                    RuntimeStatus(RuntimeState.RUNNING, variant, ready.baseUrl)
                } catch (_: Exception) {
                    RuntimeStatus(RuntimeState.FAILED, variant, ready.baseUrl)
                }
            }
        }
    }

    /**
     * 受控重启。Node 运行时无法在同一进程内 stop/restart，但服务是独立进程：
     * 解绑会触发 :kugou* 进程结束，重新绑定即得到全新的 Node 实例。
     */
    suspend fun restart(context: Context, variant: ApiVariant): RuntimeStatus {
        mutex.withLock {
            current[variant]?.let { discard(it) }
        }
        // 给独立进程死亡/rebind 冷却留出时间。
        delay(700)
        return try {
            val endpoint = endpoint(context, variant)
            RuntimeStatus(RuntimeState.RUNNING, variant, endpoint.baseUrl)
        } catch (_: Exception) {
            RuntimeStatus(RuntimeState.FAILED, variant)
        }
    }
}
