package com.hpu.selfcammonitor.utils

/**
 * YOLO 检测结果数据类
 */
data class DetectionResult(
    val className: String,     // 类别名称，如 "person", "cat", "dog"
    val classId: Int,          // 类别 ID (COCO 索引)
    val confidence: Float,     // 置信度 0-1
    val x1: Int,               // 检测框左上角 X
    val y1: Int,               // 检测框左上角 Y
    val x2: Int,               // 检测框右下角 X
    val y2: Int                // 检测框右下角 Y
) {
    /** 检测框宽度 */
    val width: Int get() = x2 - x1

    /** 检测框高度 */
    val height: Int get() = y2 - y1

    /** 检测框面积 */
    val area: Int get() = width * height

    /** 检测框中心点 */
    val centerX: Int get() = (x1 + x2) / 2
    val centerY: Int get() = (y1 + y2) / 2

    override fun toString(): String {
        return "$className(conf=${String.format("%.2f", confidence)}, box=[$x1,$y1,$x2,$y2])"
    }
}