package dev.lanmusic.app.embedded

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

enum class KugouLogLevel(val label: String, val priority: Int) {
    OFF("关闭", 0),
    ERROR("仅错误", 1),
    INFO("常规", 2),
    DEBUG("详细", 3),
    VERBOSE("全部 · 含原始响应", 4),

    ;
    companion object {
        fun from(name: String?): KugouLogLevel = entries.firstOrNull { it.name == name } ?: DEBUG
    }
}

/**
 * 在线模块日志：内存环形缓冲 + 私有文件实时追加，导出到公共 Download。
 * 所有写入都经过 sanitize()，Cookie / token / auth / 密钥不会落盘。
 */
object KugouLog {
    private const val MAX_LINES = 4000
    private const val PREFS = "kugou_log_v1"
    private const val KEY_LEVEL = "level"
    private const val FILE_NAME = "melox-online.log"
    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    @Volatile var level: KugouLogLevel = KugouLogLevel.DEBUG
        private set
    private var appContext: Context? = null
    @Volatile private var writer: java.io.BufferedWriter? = null
    private var unflushed = 0

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        level = KugouLogLevel.from(prefs.getString(KEY_LEVEL, null))
        runCatching { File(app.noBackupFilesDir, FILE_NAME).bufferedWriter(Charsets.UTF_8, 8 * 1024) }
            .getOrNull()?.let { writer = it }
        // 启动时留一条分隔，便于区分多次冷启动。
        d("LOG", "日志初始化 · 级别=" + level.label + " · 进程 " + android.os.Process.myPid())
    }

    fun setLevel(value: KugouLogLevel) {
        level = value
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_LEVEL, value.name)?.apply()
        i("LOG", "日志级别已设为 " + value.label)
    }

    fun v(tag: String, message: String) = write(4, "V", tag, message, null)
    fun d(tag: String, message: String) = write(3, "D", tag, message, null)
    fun i(tag: String, message: String) = write(2, "I", tag, message, null)
    fun w(tag: String, message: String, error: Throwable? = null) = write(1, "W", tag, message, error)
    fun e(tag: String, message: String, error: Throwable? = null) = write(1, "E", tag, message, error)

    /** 级别只在 init/setLevel 时读一次并缓存在内存，避免每条日志都读 SharedPreferences。 */
    private fun effectiveLevel(): KugouLogLevel = level

    private fun write(priority: Int, letter: String, tag: String, message: String, error: Throwable?) {
        val active = effectiveLevel()
        if (active == KugouLogLevel.OFF || priority > active.priority) return
        val sb = StringBuilder()
        sb.append(stamp.format(Date())).append(' ').append(letter).append('/').append(tag).append(": ")
            .append(sanitize(message))
        if (error != null) {
            sb.append(" | ").append(error.javaClass.simpleName).append(": ")
                .append(sanitize(error.message.orEmpty()))
            error.stackTrace?.take(4)?.forEach { sb.append("\n    at ").append(it.toString()) }
        }
        val line = sb.toString()
        synchronized(lock) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        runCatching {
            writer?.let {
                it.write(line); it.newLine()
                // 每 32 行或遇到错误行才刷盘，避免每条日志一次同步写
                if (++unflushed >= 32 || letter == "E" || letter == "W") { it.flush(); unflushed = 0 }
            } ?: appContext?.noBackupFilesDir?.let { dir ->
                File(dir, FILE_NAME).appendText(line + "\n", Charsets.UTF_8)
            }
        }
    }

    fun snapshot(): String = synchronized(lock) { lines.joinToString("\n") }

    /** 按当前级别决定响应体记录长度，始终脱敏。 */
    fun bodyPreview(text: String): String = when (effectiveLevel()) {
        KugouLogLevel.VERBOSE -> sanitize(text.take(4000))
        KugouLogLevel.DEBUG -> sanitize(text.take(400))
        KugouLogLevel.INFO -> sanitize(text.take(120))
        else -> ""
    }

    fun clear() {
        synchronized(lock) { lines.clear() }
        runCatching {
            writer?.close(); writer = null
            appContext?.noBackupFilesDir?.let { File(it, FILE_NAME).delete() }
            appContext?.noBackupFilesDir?.let { dir ->
                writer = File(dir, FILE_NAME).bufferedWriter(Charsets.UTF_8, 8 * 1024)
            }
        }
        i("LOG", "日志已清空")
    }

    /** 默认导出到 /storage/emulated/0/Download/。 */
    suspend fun export(context: Context): String = withContext(Dispatchers.IO) {
        runCatching { writer?.flush(); unflushed = 0 }
        val header = buildString {
            append("酷音 在线模块日志\n")
            append("导出时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())).append('\n')
            append("日志级别：").append(level.label).append('\n')
            append("设备：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("说明：Cookie / token / auth / 密钥均已脱敏；响应体按级别截断。\n")
            append("------------------------------------------------------------\n")
        }
        val fileText = runCatching {
            appContext?.noBackupFilesDir?.let { File(it, FILE_NAME) }
                ?.takeIf { it.exists() }?.readText(Charsets.UTF_8).orEmpty()
        }.getOrDefault("")
        val memory = snapshot()
        val all = if (fileText.length >= memory.length) fileText else memory
        // 只保留末尾 8000 行，避免跨多次冷启动的日志无限增长。
        val tail = all.lines().takeLast(8000).joinToString("\n")
        val body = StringBuilder(header).append(tail).append('\n')
        // 帧诊断属于宿主应用能力，内置运行时不依赖它。
        // best-effort：附加本进程 logcat（普通应用可能读不到，读不到就跳过）。
        runCatching {
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-t", "300", "--pid=" + android.os.Process.myPid())
            )
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            if (text.isNotBlank()) {
                body.append("\n===== logcat（本进程，末尾 300 行）=====\n")
                    .append(sanitize(text.take(60000))).append('\n')
            }
        }
        val name = "酷音-在线日志-" +
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + ".txt"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.applicationContext.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法在 Download 创建日志文件")
            resolver.openOutputStream(uri)?.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                ?: throw IOException("无法写入日志文件")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "/storage/emulated/0/Download/$name"
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建 Download 目录")
            val file = File(dir, name)
            file.writeText(body.toString(), Charsets.UTF_8)
            file.absolutePath
        }
    }

    /** 脱敏：任何凭据类键值都不落盘。用三引号原始字符串保留正则转义。 */
    fun sanitize(input: String): String {
        var out = input
        out = Regex("""(?i)\b(token|auth|secret|key|cookie|userid|dfid|open_time|password|code|mobile)=([^&;\s"',]+)""")
            .replace(out) { it.groupValues[1] + "=***" }
        out = Regex("""(?i)(Bearer\s+)[A-Za-z0-9._-]+""").replace(out, "$1***")
        out = Regex("""(?i)(X-LanMusic-Key\s*[:=]\s*)\S+""").replace(out, "$1***")
        return out
    }
}
