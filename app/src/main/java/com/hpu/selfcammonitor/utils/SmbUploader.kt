package com.hpu.selfcammonitor.utils

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbRemoteFile
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 录像完成后备份到局域网 SMB（SMB2/SMB3）共享。
 *
 * 设计约束：
 * - 本地 MediaStore 始终是主存储，上传失败不影响本地录像，也不阻塞服务停止；
 * - 从 MediaStore Uri 直接流式读取，不落临时文件；
 * - 单线程后台队列 + 失败内存重试（首次 + 3 次，间隔 2/4/8 秒）；
 * - 全程只持有 applicationContext，不持有 Service/Activity。
 */
object SmbUploader {
    private const val TAG = "SmbUploader"
    private const val PREFS_NAME = "camera_prefs"
    private const val DEFAULT_PORT = 445
    private const val BUFFER_SIZE = 64 * 1024
    private val RETRY_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L)

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SmbUploader").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    data class Config(
        val enabled: Boolean,
        val host: String,
        val port: Int,
        val share: String,
        val path: String,
        val domain: String,
        val user: String,
        val password: String
    ) {
        val isValid: Boolean get() = host.isNotBlank() && share.isNotBlank()
    }

    fun readConfig(context: Context): Config {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return Config(
            enabled = p.getBoolean("lan_sync_enabled", false),
            host = p.getString("smb_host", "")?.trim().orEmpty(),
            port = p.getInt("smb_port", DEFAULT_PORT),
            share = p.getString("smb_share", "")?.trim().orEmpty(),
            path = p.getString("smb_path", "WatchYou/videos")?.trim().orEmpty(),
            domain = p.getString("smb_domain", "")?.trim().orEmpty(),
            user = p.getString("smb_user", "")?.trim().orEmpty(),
            password = p.getString("smb_pass", "") ?: ""
        )
    }

    /** 提交一个上传任务，回调在主线程执行。未启用或配置不全时静默跳过并回调 false。 */
    fun submit(
        context: Context,
        uri: Uri,
        fileName: String,
        callback: ((Boolean, String) -> Unit)? = null
    ) {
        val app = context.applicationContext
        val config = readConfig(app)
        if (!config.enabled) {
            Log.d(TAG, "SMB 备份未启用，跳过: $fileName")
            callback?.invoke(false, "SMB 备份未启用")
            return
        }
        if (!config.isValid) {
            Log.w(TAG, "SMB 备份配置不全（主机/共享目录为空），跳过: $fileName")
            callback?.invoke(false, "SMB 配置不全")
            return
        }
        executor.execute {
            var lastError = ""
            var ok = false
            var remotePath = ""
            for (attempt in 0..RETRY_DELAYS_MS.size) {
                if (attempt > 0) {
                    try {
                        Thread.sleep(RETRY_DELAYS_MS[attempt - 1])
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                try {
                    remotePath = uploadOnce(app, config, uri, fileName)
                    ok = true
                    break
                } catch (e: Exception) {
                    lastError = "${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}"
                    Log.w(
                        TAG,
                        "SMB 上传失败（第 ${attempt + 1}/${RETRY_DELAYS_MS.size + 1} 次）: $fileName, $lastError"
                    )
                }
            }
            val message = if (ok) {
                "\\\\${config.host}\\${config.share}\\${remotePath.replace('/', '\\')}"
            } else {
                lastError
            }
            Log.i(TAG, "SMB 上传${if (ok) "成功" else "失败（已放弃）"}: $fileName, $message")
            mainHandler.post { callback?.invoke(ok, message) }
        }
    }

    /** 设置页「测试连接」用：后台建连并确认共享目录可访问。 */
    fun testConnection(context: Context, callback: (Boolean, String) -> Unit) {
        val app = context.applicationContext
        val config = readConfig(app)
        if (!config.isValid) {
            callback(false, "请先填写服务器地址和共享目录")
            return
        }
        executor.execute {
            val result = try {
                val count = withShare(config) { share -> share.list("").size }
                true to "连接成功，共享目录可见（$count 项）"
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "SMB 测试连接失败: $detail", e)
                false to detail
            }
            mainHandler.post { callback(result.first, result.second) }
        }
    }

    /** 上传一个文件，返回共享内的相对路径。 */
    private fun uploadOnce(context: Context, config: Config, uri: Uri, fileName: String): String {
        return withShare(config) { share ->
            val dateDir = SimpleDateFormat("yyyy/MM/dd", Locale.getDefault()).format(Date())
            val base = config.path.trim('/', '\\')
            val dir = if (base.isBlank()) dateDir else "$base/$dateDir"
            ensureDirectory(share, dir)
            val remotePath = "$dir/$fileName"
            val remote = share.openFile(
                remotePath,
                EnumSet.of(AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                null
            )
            var input: InputStream? = null
            try {
                input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("无法打开本地录像: $uri")
                input.use { src ->
                    remote.getOutputStream().use { dst ->
                        src.copyTo(dst, BUFFER_SIZE)
                    }
                }
            } finally {
                try { input?.close() } catch (_: Exception) {}
                try { remote.close() } catch (_: Exception) {}
            }
            remotePath
        }
    }

    /** 逐级建目录，兼容并发创建（mkdir 报已存在但 folderExists 为真时视为成功）。 */
    private fun ensureDirectory(share: DiskShare, dir: String) {
        var current = ""
        for (part in dir.split('/', '\\').filter { it.isNotBlank() }) {
            current = if (current.isEmpty()) part else "$current/$part"
            if (!share.folderExists(current)) {
                try {
                    share.mkdir(current)
                } catch (e: Exception) {
                    if (!share.folderExists(current)) throw e
                }
            }
        }
    }

    // ===== 保留期清理 / 对账用：远程文件列举与删除 =====

    /**
     * 列出备份根目录下所有 mp4 相对路径。
     * 目录结构固定为 base/yyyy/MM/dd/（见 uploadOnce），按固定层级遍历，
     * 避免依赖 smbj 的 FileAttributes 目录判断。
     */
    fun listRemoteFiles(context: Context): List<String> {
        val app = context.applicationContext
        val config = readConfig(app)
        if (!config.enabled || !config.isValid) return emptyList()
        return try {
            withShare(config) { share ->
                val base = config.path.trim('/', '\\')
                val out = mutableListOf<String>()
                if (base.isBlank() || !share.folderExists(base)) return@withShare out.toList()
                for (year in share.list(base)) {
                    val yName = year.fileName
                    if (yName == "." || yName == ".." || yName.length != 4) continue
                    val yPath = "$base/$yName"
                    if (!share.folderExists(yPath)) continue
                    for (month in share.list(yPath)) {
                        val mName = month.fileName
                        if (mName == "." || mName == ".." || mName.length != 2) continue
                        val mPath = "$yPath/$mName"
                        if (!share.folderExists(mPath)) continue
                        for (day in share.list(mPath)) {
                            val dName = day.fileName
                            if (dName == "." || dName == ".." || dName.length != 2) continue
                            val dPath = "$mPath/$dName"
                            if (!share.folderExists(dPath)) continue
                            for (file in share.list(dPath)) {
                                val fName = file.fileName
                                if (fName.endsWith(".mp4", ignoreCase = true)) {
                                    out.add("$dPath/$fName")
                                }
                            }
                        }
                    }
                }
                out.toList()
            }
        } catch (e: Exception) {
            Log.w(TAG, "列举远程文件失败: ${e.message ?: e.javaClass.simpleName}")
            emptyList()
        }
    }

    /** 删除单个远程文件；不存在视为成功（幂等） */
    fun deleteRemote(context: Context, relativePath: String): Boolean {
        return deleteRemoteBatch(context, listOf(relativePath))[relativePath] == true
    }

    /**
     * 批量删除（单次连接，供清理器用）。返回每个路径是否删除成功。
     */
    fun deleteRemoteBatch(context: Context, paths: List<String>): Map<String, Boolean> {
        if (paths.isEmpty()) return emptyMap()
        val app = context.applicationContext
        val config = readConfig(app)
        if (!config.enabled || !config.isValid) return paths.associateWith { false }
        return try {
            withShare(config) { share ->
                val result = mutableMapOf<String, Boolean>()
                for (path in paths) {
                    result[path] = try {
                        if (share.fileExists(path)) {
                            share.rm(path)
                            Log.i(TAG, "已删除远程录像: $path")
                        }
                        true
                    } catch (e: Exception) {
                        Log.w(TAG, "删除远程录像失败: $path, ${e.message}")
                        false
                    }
                }
                result.toMap()
            }
        } catch (e: Exception) {
            Log.w(TAG, "批量删除远程文件失败: ${e.message ?: e.javaClass.simpleName}")
            paths.associateWith { false }
        }
    }

    /** 远程文件是否存在 */
    fun fileExists(context: Context, relativePath: String): Boolean {
        val app = context.applicationContext
        val config = readConfig(app)
        if (!config.enabled || !config.isValid) return false
        return try {
            withShare(config) { share -> share.fileExists(relativePath) }
        } catch (e: Exception) {
            Log.w(TAG, "检查远程文件失败: $relativePath, ${e.message}")
            false
        }
    }

    /** 建立 SMB 连接并打开共享，lambda 结束后按逆序释放所有资源。 */
    private fun <T> withShare(config: Config, block: (DiskShare) -> T): T {
        val smbConfig = SmbConfig.builder()
            .withTimeout(15_000L, TimeUnit.MILLISECONDS)
            .withSoTimeout(60_000L, TimeUnit.MILLISECONDS)
            .withDfsEnabled(false)
            .build()
        val client = SMBClient(smbConfig)
        var connection: Connection? = null
        var session: Session? = null
        var share: DiskShare? = null
        try {
            connection = client.connect(config.host, config.port)
            val auth = if (config.user.isBlank()) {
                AuthenticationContext.anonymous()
            } else {
                AuthenticationContext(
                    config.user,
                    config.password.toCharArray(),
                    config.domain
                )
            }
            session = connection.authenticate(auth)
            val diskShare = session.connectShare(config.share) as? DiskShare
                ?: throw IOException("共享目录无效或不是磁盘共享: ${config.share}")
            share = diskShare
            return block(diskShare)
        } finally {
            try { share?.close() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            try { connection?.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }
}
