package com.hpu.selfcammonitor.utils

/** 日期分组（由 MediaStore 录像按天聚合而来，替代原私有目录的日期文件夹） */
data class DateFolder(
    val date: String,                 // yyyy-MM-dd
    val videos: List<VideoItem>
) {
    val count: Int get() = videos.size
    val totalSize: Long get() = videos.sumOf { it.size }
}
