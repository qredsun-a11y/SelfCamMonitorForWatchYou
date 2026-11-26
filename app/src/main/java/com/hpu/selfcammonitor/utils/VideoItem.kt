package com.hpu.selfcammonitor.utils

import android.net.Uri

/**
 * 录像条目（MediaStore 单一数据源）。
 * 用 Uri 作为唯一标识，不再依赖 File 路径（scoped storage 下 File 路径不可靠）。
 */
data class VideoItem(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val size: Long,
    val dateAddedSec: Long,
    val dateAddedMs: Long,
    val width: Int = 0,
    val height: Int = 0
) {
    /** 日期文件夹分组键，如 2026-11-25（供 RecordingsActivity 按天聚合） */
    val dateFolder: String
        get() = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            .format(java.util.Date(dateAddedMs))

    /** 是否为运动触发录像 */
    val isMotion: Boolean get() = name.startsWith("motion_")

    /** 是否为连续录像 */
    val isContinuous: Boolean get() = name.startsWith("video_")
}
