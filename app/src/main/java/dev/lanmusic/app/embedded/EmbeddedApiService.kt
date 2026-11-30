package dev.lanmusic.app.embedded

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bound-only runtime. Node 没有 restart/stop API：teardown 只能结束对应独立进程。
 * 两种平台各自运行在独立进程，因为 platform 在 Node 模块加载时被快照。
 */
abstract class EmbeddedApiService : Service() {
    companion object {
        internal const val MSG_START = 1
        internal const val MSG_READY = 2
        internal const val MSG_FAILED = 3
        internal const val CODE_PORT_IN_USE = "PORT_IN_USE"
        private val nativeStartAttempted = AtomicBoolean(false)
    }

    protected abstract val variant: ApiVariant

    private class NativePortBusyException : IOException("内置 API 本地端口被占用")

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val waiting = ArrayList<Messenger>()
    private var started = false
    private var failure: String? = null
    private var endpoint: LocalEndpoint? = null
    private var selectedPort = 0
    private var dedicatedProcess = false
    @Volatile private var dying = false
    private val terminate = Runnable {
        if (dedicatedProcess) Process.killProcess(Process.myPid())
    }
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == MSG_START) start(message)
        true
    })

    override fun onCreate() {
        super.onCreate()
        KugouLog.init(this)
        KugouLog.i("SVC", ":${variant.name} 进程 onCreate pid=" + Process.myPid())
        // Do not touch NativeBridge here: object initialization loads all three libraries.
        dedicatedProcess = Application.getProcessName() == "$packageName${variant.processSuffix}"
        failure = when {
            !dedicatedProcess -> "内置 API 必须在独立进程中运行，请检查应用安装"
            !Build.SUPPORTED_ABIS.contains("arm64-v8a") -> "内置 Node 运行时仅支持 arm64-v8a 设备"
            else -> try {
                when (Os.sysconf(OsConstants._SC_PAGESIZE)) {
                    4096L -> null
                    16384L -> "内置 Node 运行时暂不支持16KB内存页设备"
                    else -> "内置 Node 运行时仅支持4KB内存页设备"
                }
            } catch (_: Exception) {
                "无法确认设备内存页大小，内置 Node 运行时未启动"
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun start(message: Message) {
        val reply = message.replyTo ?: return
        if (dying) {
            respond(reply, MSG_FAILED, errorBundle("内置 API 进程正在退出，请重试"))
            return
        }
        failure?.let {
            respond(reply, MSG_FAILED, errorBundle(it))
            retire(500)
            return
        }
        val port = message.data.getInt("port", 0)
        if (port !in 20000..60000) {
            respond(reply, MSG_FAILED, errorBundle("内置 API 端口配置无效"))
            return
        }
        if (started && port != selectedPort) {
            respond(reply, MSG_FAILED, errorBundle("内置 API 端口已固定，请重新连接独立进程"))
            return
        }
        endpoint?.let {
            respond(reply, MSG_READY, endpointBundle(it))
            return
        }
        if (waiting.size >= 64) {
            respond(reply, MSG_FAILED, errorBundle("内置 API 启动请求过多，请稍后重试"))
            return
        }
        waiting.add(reply)
        if (started) return
        started = true // Poison-once: even extraction or native failures are terminal.
        selectedPort = port
        scope.launch {
            try {
                val ready = initialize(port)
                withContext(Dispatchers.Main.immediate) {
                    if (!dying) {
                        endpoint = ready
                        val bundle = endpointBundle(ready)
                        waiting.forEach { respond(it, MSG_READY, bundle) }
                        waiting.clear()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                withContext(Dispatchers.Main.immediate) {
                    val portBusy = error is NativePortBusyException
                    failure = if (portBusy) "内置 API 本地端口被占用，正在尝试更换端口"
                    else "内置 API 初始化失败，请重试；若持续失败请重新安装应用"
                    val bundle = errorBundle(failure!!, if (portBusy) CODE_PORT_IN_USE else null)
                    waiting.forEach { respond(it, MSG_FAILED, bundle) }
                    waiting.clear()
                    retire(500)
                }
            }
        }
    }

    private suspend fun initialize(port: Int): LocalEndpoint {
        val root = try {
            ApiBundle.install(this, variant)
        } catch (_: Exception) {
            throw IOException("内置 API 安装包校验失败")
        }
        val socketParent = File(filesDir.canonicalFile, "kr_${variant.name.lowercase()}")
        ApiBundle.privateDirectory(socketParent)
        val canonicalParent = socketParent.canonicalFile
        if (canonicalParent != socketParent) throw IOException("内置 API 通信目录无效")
        val socket = File(canonicalParent, "s.sock")
        if (socket.path.toByteArray(Charsets.UTF_8).size >= 108) throw IOException("内置 API 通信路径过长")
        val secretBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val secret = Base64.encodeToString(secretBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        secretBytes.fill(0)
        if (dying) throw CancellationException("内置 API 进程正在退出")
        if (!nativeStartAttempted.compareAndSet(false, true)) {
            throw IOException("内置 Node 运行时不可在同一进程内重复启动")
        }
        val boundPort = try {
            NativeBridge.start(root.canonicalPath, socket.path, port, secret)
        } catch (error: IllegalStateException) {
            if (error.message == "loopback bind failed") throw NativePortBusyException()
            throw error
        }
        if (boundPort != port) throw IOException("内置 API 监听端口不匹配")
        return LocalEndpoint("http://127.0.0.1:$boundPort", secret, variant).also {
            EmbeddedApi.checkHealth(it, variant)
        }
    }

    private fun endpointBundle(value: LocalEndpoint) = Bundle().apply {
        putInt("port", selectedPort)
        putString("secret", value.secret)
    }

    private fun errorBundle(message: String, code: String? = null) = Bundle().apply {
        putString("message", message)
        if (code != null) putString("code", code)
    }

    private fun respond(reply: Messenger, what: Int, bundle: Bundle) {
        try {
            reply.send(Message.obtain(null, what).apply { data = Bundle(bundle) })
        } catch (_: Exception) {
            // A cancelled/dead client must not interrupt delivery to the remaining clients.
        }
    }

    private fun retire(graceMs: Long) {
        dying = true
        main.removeCallbacks(terminate)
        main.postDelayed(terminate, graceMs)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        waiting.clear()
        retire(100)
        return false
    }

    override fun onDestroy() {
        dying = true
        waiting.clear()
        endpoint = null
        scope.cancel()
        super.onDestroy()
        main.removeCallbacks(terminate)
        main.postDelayed(terminate, 100)
    }
}

/** 酷狗音乐概念版运行时（appid 3116）。 */
class KugouLiteRuntimeService : EmbeddedApiService() {
    override val variant: ApiVariant = ApiVariant.LITE
}

/** 酷狗音乐正式版运行时（appid 1005）。 */
class KugouStandardRuntimeService : EmbeddedApiService() {
    override val variant: ApiVariant = ApiVariant.STANDARD
}
