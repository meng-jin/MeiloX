package dev.lanmusic.app.embedded

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * 内置 KuGouMusicApi 的两种平台变体。
 *
 * 上游 util/index.js 根据 process.env.platform 选择 appid/clientver：
 * - 概念版 lite  : appid 3116, clientver 11440
 * - 正式版 std   : appid 1005, clientver 20489
 *
 * 两套 API 必须运行在各自独立的 Node 进程里（platform 在模块加载时被快照），
 * 因此对应两个独立 Android 进程和两个独立 asset zip。
 */
enum class ApiVariant(
    val assetName: String,
    val bundleSha256: String,
    val processSuffix: String,
    val platformName: String,
    val appId: Int,
    val displayName: String,
) {
    LITE(
        assetName = "kugou-api.zip",
        bundleSha256 = "251014aca992ebbe819a2941e35ca161eb14dded08d120d34a707dac0e429b15",
        processSuffix = ":kugou",
        platformName = "lite",
        appId = 3116,
        displayName = "酷狗音乐概念版",
    ),
    STANDARD(
        assetName = "kugou-api-std.zip",
        bundleSha256 = "3739578aa42f0513851acf0a070a0f395c8289e3785d2980204f53ff1da066b7",
        processSuffix = ":kugou_std",
        platformName = "standard",
        appId = 1005,
        displayName = "酷狗音乐",
    );

    companion object {
        fun from(name: String?): ApiVariant = entries.firstOrNull { it.name == name } ?: LITE
    }
}

/** 校验并展开内置 API zip；任何校验失败都拒绝启动，防止替换运行时代码。 */
internal object ApiBundle {
    private const val COMMIT = "786fe07514b99158d19b24f7f5cea11977a1db67"
    private const val MAX_TOTAL = 64L * 1024 * 1024
    private const val MAX_ENTRY = 16L * 1024 * 1024

    @Synchronized
    fun install(context: Context, variant: ApiVariant): File {
        KugouLog.i("BUNDLE", "install() ${variant.name} 校验并展开 ${variant.assetName}")
        // Every launch re-hashes the asset; a completion marker alone is never trusted.
        val digest = MessageDigest.getInstance("SHA-256")
        context.assets.open(variant.assetName).use { input ->
            val buffer = ByteArray(32768)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        requireBundle(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == variant.bundleSha256)
        val base = File(context.noBackupFilesDir.canonicalFile, "kugou")
        privateDirectory(base)
        val root = File(base, "${variant.name.lowercase()}-${variant.bundleSha256}")
        base.listFiles()?.filter { it.name.startsWith(".stage-") }?.forEach(::removeTree)
        if (exists(root)) {
            try {
                validate(root, variant)
                return root.canonicalFile
            } catch (_: Exception) {
                removeTree(root)
            }
        }
        val stage = File(base, ".stage-${UUID.randomUUID()}")
        privateDirectory(stage)
        try {
            extract(context, variant.assetName, stage)
            validateContents(stage, variant)
            val marker = File(stage, ".complete")
            marker.outputStream().use { out ->
                out.write(variant.bundleSha256.toByteArray(Charsets.US_ASCII))
                out.fd.sync()
            }
            Os.chmod(marker.path, 384) // 0600
            requireBundle(stage.renameTo(root))
            validate(root, variant)
            return root.canonicalFile
        } finally {
            if (exists(stage)) removeTree(stage)
        }
    }

    private fun extract(context: Context, assetName: String, stage: File) {
        val prefix = stage.canonicalPath + File.separator
        val seen = HashSet<String>()
        var entries = 0
        var total = 0L
        ZipInputStream(context.assets.open(assetName).buffered()).use { zip ->
            val buffer = ByteArray(32768)
            while (true) {
                val entry = zip.nextEntry ?: break
                requireBundle(++entries <= 10000)
                val name = entry.name
                requireBundle(name.isNotEmpty() && !name.startsWith("/") && !name.contains('\\') &&
                    !name.contains('\u0000') && name.split('/').none { it == ".." || it == "." })
                val target = File(stage, name)
                requireBundle(target.canonicalPath.startsWith(prefix))
                requireBundle(seen.add(target.canonicalPath))
                if (entry.isDirectory) {
                    privateDirectory(target)
                } else {
                    requireBundle(entry.size <= MAX_ENTRY)
                    privateDirectory(target.parentFile!!)
                    // Ignore zip modes: all entries become regular, non-executable files.
                    requireBundle(!exists(target) && target.createNewFile())
                    Os.chmod(target.path, 384)
                    var size = 0L
                    target.outputStream().buffered().use { output ->
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            size += count
                            total += count
                            requireBundle(size <= MAX_ENTRY && total <= MAX_TOTAL)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private fun validate(root: File, variant: ApiVariant) {
        requireBundle(isDirectory(root))
        val marker = File(root, ".complete")
        requireBundle(isRegular(marker) && marker.length() == variant.bundleSha256.length.toLong() &&
            marker.readText() == variant.bundleSha256)
        validateContents(root, variant)
    }

    private fun validateContents(root: File, variant: ApiVariant) {
        checkTree(root)
        for (name in listOf("embedded-entry.js", "server.js", "package.json", "util/index.js", "node_modules/express/package.json")) {
            requireBundle(isRegular(File(root, name)))
        }
        val metadata = File(root, "embedded/version.json")
        requireBundle(isRegular(metadata) && metadata.length() <= 16384)
        val version = JSONObject(metadata.readText())
        requireBundle(version.optInt("schema") == 1 && version.optInt("protocol") == 1 &&
            version.optString("platform") == variant.platformName && version.optInt("appid") == variant.appId &&
            version.optString("commit") == COMMIT && version.optString("node") == "18.20.4" &&
            version.optInt("routes") == 242)
        val modules = File(root, "module")
        requireBundle(isDirectory(modules) && modules.listFiles()?.count { it.name.endsWith(".js") && isRegular(it) } == 242)
        requireBundle(isDirectory(File(root, "node_modules")))
    }

    private fun checkTree(file: File) {
        val mode = Os.lstat(file.path).st_mode
        requireBundle(!OsConstants.S_ISLNK(mode))
        if (OsConstants.S_ISDIR(mode)) {
            Os.chmod(file.path, 448) // 0700
            (file.listFiles() ?: throw IOException("内置 API 目录无法读取")).forEach(::checkTree)
        } else {
            requireBundle(OsConstants.S_ISREG(mode))
            Os.chmod(file.path, 384)
        }
    }

    internal fun privateDirectory(file: File) {
        if (!exists(file)) {
            val parent = file.parentFile ?: throw IOException("内置 API 目录无效")
            if (!parent.isDirectory) privateDirectory(parent)
            requireBundle(file.mkdir())
        }
        requireBundle(isDirectory(file))
        Os.chmod(file.path, 448)
    }

    private fun isDirectory(file: File) = exists(file) && OsConstants.S_ISDIR(Os.lstat(file.path).st_mode)
    private fun isRegular(file: File) = exists(file) && OsConstants.S_ISREG(Os.lstat(file.path).st_mode)
    private fun exists(file: File): Boolean = try {
        Os.lstat(file.path)
        true
    } catch (error: ErrnoException) {
        if (error.errno == OsConstants.ENOENT) false else throw error
    }

    /** lstat first, so even corrupt staging trees cannot redirect recursive deletion. */
    private fun removeTree(file: File) {
        if (!exists(file)) return
        if (OsConstants.S_ISDIR(Os.lstat(file.path).st_mode)) {
            (file.listFiles() ?: throw IOException("内置 API 暂存目录无法清理")).forEach(::removeTree)
        }
        requireBundle(file.delete())
    }

    private fun requireBundle(value: Boolean) {
        if (!value) throw IOException("内置 API 安装包校验失败，请重新安装应用")
    }
}
