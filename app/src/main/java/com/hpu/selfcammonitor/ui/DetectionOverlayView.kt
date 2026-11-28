package com.hpu.selfcammonitor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import org.json.JSONArray
import org.json.JSONException

/**
 * 叠加在 PreviewActivity 的 ImageView 之上的识别框层。
 *
 * 坐标来自 MJPEG 帧头的 X-Boxes（JPEG 像素空间），按 ImageView 的 fitCenter
 * 规则映射到 View；检测时间戳按 TTL 过期，避免静止后残留旧框。
 * 只在 UI 线程 10fps 解码后重绘一次，不新增相机用例或采集链路。
 */
class DetectionOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Box(
        val x1: Int, val y1: Int, val x2: Int, val y2: Int,
        val label: String, val confidence: Float
    )

    private val boxPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FF3B30")
        strokeWidth = 3f
        isAntiAlias = true
    }
    private val labelBgPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#D50000")
    }
    private val labelPaint = Paint().apply {
        color = Color.WHITE
        textSize = 26f
        isAntiAlias = true
    }

    @Volatile
    private var boxes: List<Box> = emptyList()
    @Volatile
    private var detectedAtMs = 0L
    @Volatile
    private var imageWidth = 0
    @Volatile
    private var imageHeight = 0

    /** 由 PreviewActivity 在解码帧后调用（UI 线程） */
    fun update(boxJson: String?, detectedAt: Long, bitmapWidth: Int, bitmapHeight: Int) {
        boxes = parseBoxes(boxJson)
        detectedAtMs = detectedAt
        imageWidth = bitmapWidth
        imageHeight = bitmapHeight
        invalidate()
    }

    fun clear() {
        boxes = emptyList()
        detectedAtMs = 0L
        invalidate()
    }

    private fun parseBoxes(json: String?): List<Box> {
        if (json.isNullOrEmpty()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                try {
                    val o = array.getJSONObject(i)
                    Box(
                        x1 = o.getInt("x1"), y1 = o.getInt("y1"),
                        x2 = o.getInt("x2"), y2 = o.getInt("y2"),
                        label = o.optString("l", ""),
                        confidence = o.optDouble("c", 0.0).toFloat()
                    )
                } catch (_: JSONException) { null }
            }
        } catch (_: JSONException) { emptyList() }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (boxes.isEmpty() || detectedAtMs <= 0L) return
        if (System.currentTimeMillis() - detectedAtMs > TTL_MS) return
        if (imageWidth <= 0 || imageHeight <= 0) return

        // ImageView fitCenter：等比缩放并居中
        val scale = minOf(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        val drawnW = imageWidth * scale
        val drawnH = imageHeight * scale
        val dx = (width - drawnW) / 2f
        val dy = (height - drawnH) / 2f

        for (b in boxes) {
            val l = dx + b.x1 * scale
            val t = dy + b.y1 * scale
            val r = dx + b.x2 * scale
            val bottom = dy + b.y2 * scale
            canvas.drawRect(l, t, r, bottom, boxPaint)

            val label = "${b.label} ${(b.confidence * 100).toInt()}%"
            val bounds = Rect()
            labelPaint.getTextBounds(label, 0, label.length, bounds)
            val ly = (t - 8f).coerceAtLeast(bounds.height().toFloat() + 8f)
            canvas.drawRect(l, ly - bounds.height() - 6f, l + bounds.width() + 12f, ly + 6f, labelBgPaint)
            canvas.drawText(label, l + 6f, ly, labelPaint)
        }
    }

    companion object {
        private const val TTL_MS = 1200L
    }
}
