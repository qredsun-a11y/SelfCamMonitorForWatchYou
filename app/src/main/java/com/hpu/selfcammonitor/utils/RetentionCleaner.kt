package com.hpu.selfcammonitor.utils

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 录像保留期清理与本地/SMB 对账。
 *
 * 触发：WebService 启动时一次 + 每 6 小时一次 + Web 配置页「立即清理」。
 * 同步执行（SMB 连接本身阻塞），由调用方决定是否放后台线程。
 *
 * 关键约束（来自定稿方案）：
 * 1. 判定新旧只能用文件名里的时间戳（motion_yyyyMMdd_HHmmss.mp4 / video_...），
 *    不能用远程目录日期——uploadOnce 按"上传当天"建 yyyy/MM/dd 目录，跨零点会错位。
 * 2. 清理顺序：先删 SMB 副本成功 → 再删本地（记录+文件）。
 *    SMB 删除失败则本地不删，留到下轮重试，杜绝"本地已删、远程残留"的幽灵备份。
 * 3. 远程孤儿（SMB 有、本地无）只删本 App 命名前缀的文件，不碰用户手动放进去的东西。
 * 4. 本地有、SMB 无且未过期 → 补传（现有 upload 失败只重试 3 次，无持久化队列，对账补上）。
 */
object RetentionCleaner {
    private const val TAG = "RetentionCleaner"

    private data class RemoteFile(val path: String, val name: String)

    /** 从文件名解析录像日期（毫秒）；解析失败返回 null */
    private fun parseDateFromName(name: String): Long? {
        val m = Regex("^(?:motion|video)_(\\d{8}_\\d{6})\\.mp4$", RegexOption.IGNORE_CASE)
            .find(name) ?: return null
        return try {
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).parse(m.groupValues[1])?.time
        } catch (e: Exception) {
            null
        }
    }

    /** 是否本 App 命名的录像文件 */
    private fun isAppVideo(name: String): Boolean =
        name.startsWith("motion_", true) || name.startsWith("video_", true)

    /**
     * 执行一次清理+对账。返回给用户看的简短结果。
     */
    fun runOnce(context: Context): String {
        val app = context.applicationContext
        val days = (SettingsRepository.get(app, "retention_days") as? Number)?.toInt() ?: 30
        val cutoff = System.currentTimeMillis() - days * 24L * 3600L * 1000L
        val smbConfig = SmbUploader.readConfig(app)
        val smbEnabled = smbConfig.enabled && smbConfig.isValid

        val local = StorageUtil.queryVideos(app)
        val remote = if (smbEnabled) {
            SmbUploader.listRemoteFiles(app).mapNotNull { path ->
                val name = path.substringAfterLast('/')
                if (isAppVideo(name)) RemoteFile(path, name) else null
            }
        } else emptyList()

        val localByName = local.associateBy { it.name }
        val remoteByName = remote.associateBy { it.name }

        var deletedLocal = 0
        var deletedRemote = 0
        var reuploaded = 0
        var failed = 0

        // ---- 1. 本地录像：过期的删，缺备份的补传 ----
        for (item in local) {
            val fileDate = parseDateFromName(item.name) ?: item.dateAddedMs
            val expired = fileDate < cutoff
            val remoteFile = remoteByName[item.name]

            if (expired) {
                // 先删远程副本：SMB 不可达/删除失败时，本地不删，留重试
                if (smbEnabled && remoteFile != null) {
                    if (SmbUploader.deleteRemote(app, remoteFile.path)) {
                        deletedRemote++
                    } else {
                        Log.w(TAG, "远程删除失败，跳过本地删除: ${item.name}")
                        failed++
                        continue
                    }
                }
                if (StorageUtil.deleteVideoCompletely(app, item.uri, item.name)) {
                    deletedLocal++
                    Log.i(TAG, "已清理过期录像: ${item.name} (保留 $days 天)")
                } else {
                    failed++
                }
            } else if (smbEnabled && remoteFile == null) {
                // 未过期但远程缺失：补传（IS_PENDING 未完成的录像不补传）
                SmbUploader.submit(app, item.uri, item.name) { ok, _ ->
                    Log.i(TAG, "对账补传 ${item.name}: ${if (ok) "成功" else "失败"}")
                }
                reuploaded++
            }
        }

        // ---- 2. 远程孤儿：SMB 有、本地无，且过期才删（避免误删刚录像还没落库的项）----
        val orphans = mutableListOf<String>()
        for (rf in remote) {
            if (rf.name in localByName) continue
            val fileDate = parseDateFromName(rf.name) ?: continue  // 解析不出日期的不动，保守
            if (fileDate < cutoff) orphans.add(rf.path)
        }
        if (orphans.isNotEmpty()) {
            val results = SmbUploader.deleteRemoteBatch(app, orphans)
            results.values.count { it }.let { deletedRemote += it }
            failed += results.values.count { !it }
        }

        val summary = "本地删除 $deletedLocal 个，远程删除 $deletedRemote 个，" +
            "补传 $reuploaded 个，失败 $failed 个"
        Log.i(TAG, "保留期清理完成（$days 天）: $summary")
        return summary
    }

    /**
     * 供 WebService 定时调用：放后台线程，避免阻塞。
     */
    fun runOnceAsync(context: Context, onDone: ((String) -> Unit)? = null) {
        Thread {
            val result = try {
                runOnce(context)
            } catch (e: Exception) {
                Log.e(TAG, "清理异常", e)
                "清理异常：${e.message ?: e.javaClass.simpleName}"
            }
            onDone?.invoke(result)
        }.apply { isDaemon = true; name = "RetentionCleaner" }.start()
    }
}
