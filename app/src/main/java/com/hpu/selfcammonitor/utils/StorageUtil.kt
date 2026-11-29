package com.hpu.selfcammonitor.utils

import android.app.RecoverableSecurityException
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录像统一存储到 MediaStore 公共目录 Movies/WatchYou/videos/（单一数据源）：
 * - 系统相册可见、卸载 App 后保留
 * - App 内录像列表直接从 MediaStore 查询，删除直接删 MediaStore 记录
 *
 * 录像本身用 CameraX MediaStoreOutputOptions 直接写入，不经过 App 私有目录。
 */
object StorageUtil {
    private const val TAG = "StorageUtil"
    private const val APP_DIR = "WatchYou"
    private const val VIDEOS_DIR = "videos"
    val RELATIVE_PATH = "${Environment.DIRECTORY_MOVIES}/$APP_DIR/$VIDEOS_DIR"

    private val nameFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())

    /** 生成录像文件名：motion_yyyyMMdd_HHmmss / video_yyyyMMdd_HHmmss */
    fun makeFileName(prefix: String): String = "${prefix}_${nameFormat.format(Date())}.mp4"

    /**
     * 构造写入 MediaStore 的 ContentValues（供 MediaStoreOutputOptions 使用）。
     * API 29+ 用 RELATIVE_PATH；低版本用 DATA 绝对路径。
     */
    fun buildContentValues(fileName: String): ContentValues {
        return ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            } else {
                @Suppress("DEPRECATION")
                val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                val destDir = java.io.File(moviesDir, "$APP_DIR/$VIDEOS_DIR").apply { mkdirs() }
                put(MediaStore.Video.Media.DATA, java.io.File(destDir, fileName).absolutePath)
            }
            put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
        }
    }

    /** 录像完成后调用：清除 IS_PENDING，使视频在相册可见 */
    fun markPendingComplete(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                context.contentResolver.update(uri, values, null, null)
                Log.i(TAG, "✅ 录像已存入相册: $uri")
            } catch (e: Exception) {
                Log.e(TAG, "清除 IS_PENDING 失败: $uri", e)
            }
        }
    }

    /**
     * 按文件名从 MediaStore 反查 Uri（CameraX 录制完成后用）。
     * 避开 VideoRecordEvent.Finalize.getOutputResults() 在不同 CameraX 版本的 API 差异。
     */
    fun findUriByFileName(context: Context, fileName: String): Uri? {
        val projection = arrayOf(MediaStore.Video.Media._ID)
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} = ?"
        val cursor = try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, arrayOf(fileName), null
            )
        } catch (e: Exception) {
            Log.e(TAG, "按文件名查询录像失败: $fileName", e)
            null
        } ?: return null
        cursor.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media._ID))
                return Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id.toString())
            }
        }
        return null
    }

    /** 录像完成后写入真实时长（MediaStoreOutputOptions 录制时 DURATION 未知） */
    fun updateDuration(context: Context, uri: Uri) {
        try {
            val retriever = android.media.MediaMetadataRetriever()
            val durationMs = try {
                retriever.setDataSource(context, uri)
                retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
            // 只写时长；SIZE 由 MediaStore/底层文件自行维护，写 0 会导致存储统计恒为 0
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DURATION, durationMs)
            }
            context.contentResolver.update(uri, values, null, null)
            Log.d(TAG, "更新录像时长: $uri, duration=${durationMs}ms")
        } catch (e: Exception) {
            Log.w(TAG, "更新录像时长失败: $uri", e)
        }
    }

    /** 录像失败时删除 MediaStore 中的空记录 */
    fun deletePending(context: Context, uri: Uri) {
        try {
            context.contentResolver.delete(uri, null, null)
            Log.w(TAG, "已删除失败录像记录: $uri")
        } catch (e: Exception) {
            Log.e(TAG, "删除失败录像记录异常: $uri", e)
        }
    }

    /**
     * 彻底删除录像：MediaStore 记录 + 磁盘文件都删掉。
     *
     * deletePending() 只删索引不删文件，会留下孤立 mp4；本函数用于"按时长自动清理"
     * 这类必须真正释放空间的场景。
     * 安全约束：只删 DISPLAY_NAME 匹配且 RELATIVE_PATH 落在本 App 目录下的文件，
     * 绝不误删其它应用的视频。
     *
     * @return 是否删除了 MediaStore 记录
     */
    fun deleteVideoCompletely(context: Context, uri: Uri, fileName: String): Boolean {
        // 删除前先读出真实路径（删记录后 cursor 就没了）
        var absPath: String? = null
        val projection = arrayOf(MediaStore.Video.Media.DATA, MediaStore.Video.Media.RELATIVE_PATH)
        try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val rel = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH))
                    // 只处理本 App 目录，且文件名一致，防止误删
                    if (rel == null || !rel.startsWith(RELATIVE_PATH)) {
                        Log.w(TAG, "拒绝删除非本 App 目录录像: $uri, rel=$rel")
                        return false
                    }
                    absPath = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.DATA))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "查询待删录像路径失败: $uri", e)
        }

        // 关键：录像刚 Finalize 时 IS_PENDING=1，文件仍被 CameraX 持有。
        // 不先清 pending 就 delete() 会失败（实测留下孤立 mp4）→ 先置 0 释放。
        markPendingComplete(context, uri)

        val deleted = try {
            context.contentResolver.delete(uri, null, null) > 0
        } catch (e: Exception) {
            Log.e(TAG, "删除录像记录异常: $uri", e)
            false
        }

        // 记录删掉后再删物理文件；用绝对路径 + 文件名双重校验
        if (deleted && absPath != null) {
            try {
                val file = java.io.File(absPath!!)
                if (file.exists() && file.name == fileName && file.delete()) {
                    Log.w(TAG, "已彻底删除短录像(记录+文件): $fileName")
                } else {
                    Log.w(TAG, "录像记录已删但文件未删: $absPath")
                }
            } catch (e: Exception) {
                Log.e(TAG, "删除录像文件异常: $absPath", e)
            }
        }
        return deleted
    }

    /**
     * 判断录像文件是否真的有内容（字节数 > 0）。
     *
     * 用于「录像异常结束」时决定是丢弃还是保留：
     * MediaStore 在 IS_PENDING 阶段的 SIZE 字段可能尚未回填，
     * 因此直接用 openFileDescriptor 拿真实文件大小，比查 SIZE 可靠。
     */
    fun hasContent(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
                fd.statSize > 0
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "读取录像文件大小失败: $uri", e)
            false
        }
    }

    /**
     * 查询本 App 的所有录像，按添加时间倒序。
     * 用 RELATIVE_PATH/DATA 过滤，避免混入其它应用的视频。
     */
    fun queryVideos(context: Context): List<VideoItem> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT
        )
        val selection: String
        val args: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            args = arrayOf("$RELATIVE_PATH%")
        } else {
            @Suppress("DEPRECATION")
            selection = "${MediaStore.Video.Media.DATA} LIKE ?"
            args = arrayOf("%/$RELATIVE_PATH/%")
        }
        val sort = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        val result = mutableListOf<VideoItem>()
        val cursor = try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection, selection, args, sort
            )
        } catch (e: Exception) {
            Log.e(TAG, "查询录像失败", e)
            null
        } ?: return emptyList()

        cursor.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            val wCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val hCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val dateSec = c.getLong(dateCol)
                result.add(
                    VideoItem(
                        uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id.toString()),
                        name = c.getString(nameCol) ?: "",
                        durationMs = c.getLong(durCol),
                        size = c.getLong(sizeCol),
                        dateAddedSec = dateSec,
                        dateAddedMs = dateSec * 1000L,
                        width = c.getInt(wCol),
                        height = c.getInt(hCol)
                    )
                )
            }
        }
        Log.d(TAG, "查询到 ${result.size} 个录像")
        return result
    }

    /**
     * 一次性清理旧版本遗留的私有目录录像（已改用 MediaStore 单一数据源）。
     * 旧录像不迁移，直接删除以释放空间、避免残留占存储。
     */
    fun cleanupLegacyRecordings(context: Context) {
        val legacyDir = java.io.File(context.getExternalFilesDir(null), "Recordings")
        if (!legacyDir.exists()) return
        try {
            val files = legacyDir.walkTopDown().filter { it.isFile }.toList()
            val bytes = files.sumOf { it.length() }
            val ok = legacyDir.deleteRecursively()
            Log.i(TAG, "清理旧录像目录: ${files.size} 个文件, $bytes 字节, 成功=$ok, path=${legacyDir.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "清理旧录像目录失败: ${legacyDir.absolutePath}", e)
        }
    }

    /** 删除结果：Deleted=已删除；NeedAuth=需用户授权（带 IntentSender）；Failed=失败 */
    sealed class DeleteResult {
        object Deleted : DeleteResult()
        data class NeedAuth(val sender: IntentSender) : DeleteResult()
        object Failed : DeleteResult()
    }

    /**
     * 删除一条录像（直接删 MediaStore 记录，系统相册同步消失）。
     * Android 10+ 对非本 App 归属的条目会抛 RecoverableSecurityException，
     * 此时返回 NeedAuth，由调用方拉起系统授权后再重试。
     */
    fun deleteVideoDetailed(context: Context, uri: Uri): DeleteResult {
        return try {
            val rows = context.contentResolver.delete(uri, null, null)
            Log.i(TAG, "删除录像 $uri, rows=$rows")
            if (rows > 0) DeleteResult.Deleted else DeleteResult.Failed
        } catch (e: RecoverableSecurityException) {
            Log.i(TAG, "删除录像需用户授权: $uri")
            DeleteResult.NeedAuth(e.userAction.actionIntent.intentSender)
        } catch (e: Exception) {
            Log.e(TAG, "删除录像失败: $uri", e)
            DeleteResult.Failed
        }
    }

    /** 兼容旧调用：仅判断是否删除成功，授权场景返回 false */
    fun deleteVideo(context: Context, uri: Uri): Boolean =
        deleteVideoDetailed(context, uri) is DeleteResult.Deleted
}
