package com.hpu.selfcammonitor.utils

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.DataType
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * YOLOv5n-int8 目标检测器
 * 基于 WatchYou 的 ObjectDetector 实现，适配 SelfCamMonitor 架构
 */
class ObjectDetector(private val context: Context) {

    companion object {
        private const val TAG = "ObjectDetector"
        private const val MODEL_PATH = "yolov5n_int8.tflite"
        private const val INPUT_SIZE = 640
        private const val CONFIDENCE_THRESHOLD = 0.5f
        private const val IOU_THRESHOLD = 0.45f

        // 目标类别：person(0), bird(14), cat(15), dog(16), horse(17), sheep(18), cow(19)
        private val TARGET_CLASSES = setOf(0, 14, 15, 16, 17, 18, 19)
        private val CLASS_NAMES = mapOf(
            0 to "person", 14 to "bird", 15 to "cat", 16 to "dog",
            17 to "horse", 18 to "sheep", 19 to "cow"
        )

        // 暴露给 SettingsActivity 使用
        val ALL_CLASS_NAMES = CLASS_NAMES
    }

    private var interpreter: Interpreter? = null
    private var inputShape: IntArray = intArrayOf(1, INPUT_SIZE, INPUT_SIZE, 3)
    private var outputShape: IntArray = intArrayOf(1, 25200, 85)
    private var inputSizeBytes: Int = 1 * INPUT_SIZE * INPUT_SIZE * 3 * 4 // float32 = 4 bytes

    // 协程作用域，用于异步检测
    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Default + job)

    // 当前正在检测的标志
    @Volatile
    private var isDetecting = false

    // 可配置阈值（由 HybridDetector 从设置页传入；原先硬编码 0.5 导致用户设置 0.2 不生效）
    @Volatile
    private var confidenceThreshold = CONFIDENCE_THRESHOLD
    @Volatile
    private var iouThreshold = IOU_THRESHOLD

    fun setThresholds(confidence: Float, iou: Float) {
        confidenceThreshold = confidence.coerceIn(0.01f, 0.95f)
        iouThreshold = iou.coerceIn(0.05f, 0.95f)
        Log.d(TAG, "阈值已更新: confidence=$confidenceThreshold, iou=$iouThreshold")
    }

    // 调试计数器
    private var debugCount = 0
    private var detectLogCount = 0

    init {
        loadModel()
    }

    /**
     * 从 assets 加载模型文件到 ByteBuffer
     */
    private fun loadModelFile(path: String): ByteBuffer {
        val bytes = ByteArrayOutputStream()
        context.assets.open(path).use { input ->
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                bytes.write(buffer, 0, bytesRead)
            }
        }
        val byteBuffer = ByteBuffer.allocateDirect(bytes.size())
        byteBuffer.order(ByteOrder.nativeOrder())
        byteBuffer.put(bytes.toByteArray())
        byteBuffer.rewind()
        return byteBuffer
    }

    /**
     * 初始化 TFLite 解释器
     */
    private fun loadModel() {
        try {
            val options = Interpreter.Options().apply {
                numThreads = 2
                useNNAPI = false
            }
            interpreter = Interpreter(loadModelFile(MODEL_PATH), options)

            // 使用 Python 检查确定的已知模型形状
            // Input: [1, 640, 640, 3] float32
            // Output: [1, 25200, 85] float32
            inputShape = intArrayOf(1, INPUT_SIZE, INPUT_SIZE, 3)
            outputShape = intArrayOf(1, 25200, 85)
            inputSizeBytes = inputShape[1] * inputShape[2] * inputShape[3] * 4

            Log.i(TAG, "Model loaded. inputShape=${inputShape.contentToString()}, inputSizeBytes=$inputSizeBytes, outputShape=${outputShape.contentToString()}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load model", e)
        }
    }

    /**
     * 同步检测接口（阻塞当前线程）
     * @param bitmap 输入图片
     * @return 检测结果列表
     */
    fun detect(bitmap: Bitmap): List<DetectionResult> {
        val interpreter = this.interpreter ?: return emptyList()
        val results = mutableListOf<DetectionResult>()

        try {
            val scaled = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
            val inputBuffer = fillInputBuffer(scaled)

            // 验证输入缓冲区大小
            if (inputBuffer.capacity() != inputSizeBytes) {
                Log.e(TAG, "Input buffer size mismatch: got ${inputBuffer.capacity()}, expected $inputSizeBytes")
                scaled.recycle()
                return emptyList()
            }

            // 使用 ByteBuffer 作为输出
            val outputSizeBytes = outputShape[1] * outputShape[2] * 4
            val outputByteBuffer = ByteBuffer.allocateDirect(outputSizeBytes)
            outputByteBuffer.order(ByteOrder.nativeOrder())

            Log.d(TAG, "Running inference...")
            interpreter.run(inputBuffer, outputByteBuffer)
            Log.d(TAG, "Inference complete")

            // 关键：rewind() 必须在 asFloatBuffer() 之前调用
            outputByteBuffer.rewind()
            val output = outputByteBuffer.asFloatBuffer()
            val numDetections = outputShape[1].toInt()
            val elementsPerDetection = outputShape[2].toInt()

            Log.d(TAG, "Output: numDetections=$numDetections, elementsPerDetection=$elementsPerDetection, totalElements=${output.capacity()}")

            // === 诊断日志：统计原始置信度分布（每 20 次打一次，避免刷屏）===
            if (detectLogCount % 20 == 0) {
                var cnt01 = 0; var cnt03 = 0; var cnt05 = 0
                var maxObjConf = 0f
                for (i in 0 until numDetections) {
                    val objConf = output.get(i * elementsPerDetection + 4)
                    if (objConf > maxObjConf) maxObjConf = objConf
                    if (objConf > 0.1f) cnt01++
                    if (objConf > 0.3f) cnt03++
                    if (objConf > 0.5f) cnt05++
                }
                Log.i(TAG, "📊 置信度分布: max=${String.format("%.4f", maxObjConf)}, >0.1:$cnt01, >0.3:$cnt03, >0.5:$cnt05, 使用阈值=$confidenceThreshold")
            }
            detectLogCount++

            // 解析 YOLOv5 输出格式: [x_center, y_center, width, height, confidence, class_0...class_79]
            // 采用 objectness × classProb 作为最终得分（YOLOv5 标准做法，比单用 objectness 更准）
            val candidates = mutableListOf<DetectionResult>()
            for (i in 0 until numDetections) {
                val baseOffset = i * elementsPerDetection
                val xCenter = output.get(baseOffset + 0)
                val yCenter = output.get(baseOffset + 1)
                val width = output.get(baseOffset + 2)
                val height = output.get(baseOffset + 3)
                val objectness = output.get(baseOffset + 4)

                if (objectness >= confidenceThreshold) {
                    var maxClassProb = 0f
                    var classId = -1
                    for (c in 0 until 80) {
                        val prob = output.get(baseOffset + 5 + c)
                        if (prob > maxClassProb) {
                            maxClassProb = prob
                            classId = c
                        }
                    }

                    if (classId in TARGET_CLASSES && maxClassProb > 0) {
                        val x = xCenter * INPUT_SIZE
                        val y = yCenter * INPUT_SIZE
                        val w = width * INPUT_SIZE
                        val h = height * INPUT_SIZE
                        val x1 = (x - w / 2).toInt().coerceAtLeast(0)
                        val y1 = (y - h / 2).toInt().coerceAtLeast(0)
                        val x2 = (x + w / 2).toInt().coerceAtMost(INPUT_SIZE)
                        val y2 = (y + h / 2).toInt().coerceAtMost(INPUT_SIZE)

                        candidates.add(DetectionResult(
                            className = CLASS_NAMES[classId] ?: "unknown",
                            classId = classId,
                            // YOLOv5 最终置信度 = objectness × classProb；若模型输出已含此值则二者接近
                            confidence = objectness * maxClassProb,
                            x1 = x1, y1 = y1, x2 = x2, y2 = y2
                        ))
                    }
                }
            }

            // NMS：按置信度降序，抑制 IoU 超阈值的重叠框（同类之间才比较）
            results.addAll(applyNms(candidates, iouThreshold))
            if (results.isNotEmpty()) {
                Log.i(TAG, "🎯 NMS 后保留 ${results.size} 个目标: ${results.joinToString(", ") { "${it.className}(${String.format("%.2f", it.confidence)})" }}")
            }
            scaled.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "Detection failed", e)
        }
        return results
    }

    /**
     * 非极大值抑制（NMS）：按置信度降序保留框，抑制与已保留框 IoU 超阈值的同类别重叠框。
     * @param iouThreshold IoU 阈值，越大保留越多重叠框
     */
    private fun applyNms(candidates: List<DetectionResult>, iouThreshold: Float): List<DetectionResult> {
        val sorted = candidates.sortedByDescending { it.confidence }
        val kept = mutableListOf<DetectionResult>()
        for (candidate in sorted) {
            var suppress = false
            for (sel in kept) {
                if (sel.classId != candidate.classId) continue  // 不同类别不互相抑制
                val iou = computeIou(sel, candidate)
                if (iou > iouThreshold) {
                    suppress = true
                    break
                }
            }
            if (!suppress) kept.add(candidate)
        }
        return kept
    }

    /** 计算两个框的交并比（IoU） */
    private fun computeIou(a: DetectionResult, b: DetectionResult): Float {
        val ix1 = maxOf(a.x1, b.x1)
        val iy1 = maxOf(a.y1, b.y1)
        val ix2 = minOf(a.x2, b.x2)
        val iy2 = minOf(a.y2, b.y2)
        val interW = (ix2 - ix1).coerceAtLeast(0)
        val interH = (iy2 - iy1).coerceAtLeast(0)
        val interArea = interW * interH
        val areaA = (a.x2 - a.x1).coerceAtLeast(0) * (a.y2 - a.y1).coerceAtLeast(0)
        val areaB = (b.x2 - b.x1).coerceAtLeast(0) * (b.y2 - b.y1).coerceAtLeast(0)
        val union = areaA + areaB - interArea
        return if (union <= 0) 0f else interArea.toFloat() / union
    }

    /**
     * 异步检测接口（非阻塞）
     * @param bitmap 输入图片
     * @param callback 回调接收检测结果
     */
    fun detectAsync(bitmap: Bitmap, callback: (List<DetectionResult>) -> Unit) {
        if (isDetecting) {
            // 如果正在检测，直接回调空结果避免阻塞
            callback(emptyList())
            return
        }

        scope.launch {
            isDetecting = true
            try {
                val results = detect(bitmap)
                callback(results)
            } finally {
                isDetecting = false
            }
        }
    }

    /**
     * 填充输入缓冲区（归一化到 0-1）
     */
    private fun fillInputBuffer(bitmap: Bitmap): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(inputSizeBytes)
        buffer.order(ByteOrder.nativeOrder())
        buffer.rewind()

        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

        // NHWC format: [1, H, W, 3] - write R, G, B for each pixel
        for (pixel in pixels) {
            buffer.putFloat((pixel shr 16 and 0xFF) / 255.0f) // R
            buffer.putFloat((pixel shr 8 and 0xFF) / 255.0f)  // G
            buffer.putFloat((pixel and 0xFF) / 255.0f)       // B
        }
        buffer.rewind()
        Log.d(TAG, "Input buffer filled: ${buffer.capacity()} bytes")
        return buffer
    }

    /**
     * 从 ImageProxy 创建用于检测的 Bitmap（640x640）
     *
     * 第一步优化：移植自 android 项目 DetectionService.kt.backup 的完整 YUV→RGB(BT.601) 彩色转换。
     * 原实现只取 Y 平面灰度填 R=G=B，丢失色彩信息，YOLOv5(RGB 训练) 精度受损。
     * 本实现直接按 plane.rowStride / pixelStride 索引，边采样边转换到 640x640，避免全分辨率拷贝。
     */
    fun createDetectionBitmap(imageProxy: androidx.camera.core.ImageProxy): Bitmap? {
        val width = imageProxy.width
        val height = imageProxy.height
        val mediaImage = imageProxy.image ?: return null

        // === 诊断：打印图像格式，确认是否为 YUV_420_888（仅前 2 次，避免刷屏）===
        if (debugCount < 2) {
            Log.d(TAG, "🖼 ImageProxy: format=${mediaImage.format} (YUV_420_888=${android.graphics.ImageFormat.YUV_420_888}), " +
                    "${width}x${height}, planes=${mediaImage.planes.size}")
        }

        val bitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val rgbArray = IntArray(INPUT_SIZE * INPUT_SIZE)

        // === letterbox：等比缩放 + 居中填充，避免 640x480 强行拉伸成 640x640 让人形变形 ===
        // scale = min(目标宽/源宽, 目标高/源高)，padding 用 YOLO 标准的 114 灰
        val scale = minOf(INPUT_SIZE.toFloat() / width, INPUT_SIZE.toFloat() / height)
        val scaledW = (width * scale).toInt()
        val scaledH = (height * scale).toInt()
        val offsetX = (INPUT_SIZE - scaledW) / 2
        val offsetY = (INPUT_SIZE - scaledH) / 2
        val padColor = 0xFF000000.toInt() or (114 shl 16) or (114 shl 8) or 114
        // 目标坐标 (dx,dy) → 源坐标：先减 padding 偏移，再除以缩放比
        val invScale = 1f / scale

        // 判断是否可做彩色转换：需要 YUV_420_888 且至少 3 个平面
        val canConvertColor = mediaImage.format == android.graphics.ImageFormat.YUV_420_888 &&
                mediaImage.planes.size >= 3

        if (canConvertColor) {
            val yPlane = mediaImage.planes[0]
            val uPlane = mediaImage.planes[1]
            val vPlane = mediaImage.planes[2]
            val yBuf = yPlane.buffer; val yRowStride = yPlane.rowStride; val yPixelStride = yPlane.pixelStride
            val uBuf = uPlane.buffer; val uRowStride = uPlane.rowStride; val uPixelStride = uPlane.pixelStride
            val vBuf = vPlane.buffer; val vRowStride = vPlane.rowStride; val vPixelStride = vPlane.pixelStride

            // === 原始平面数据诊断（前3次）：判断白屏是数据本身还是转换问题 ===
            if (debugCount < 3) {
                var yMin = 255; var yMax = 0; var ySum = 0L; var yN = 0
                for (sy in 0 until height step 8) {
                    for (sx in 0 until width step 8) {
                        val v = yBuf.get(sy * yRowStride + sx * yPixelStride).toInt() and 0xFF
                        yMin = minOf(yMin, v); yMax = maxOf(yMax, v); ySum += v; yN++
                    }
                }
                val uMid = uBuf.get((height / 4) * uRowStride + (width / 4) * uPixelStride).toInt() and 0xFF
                val vMid = vBuf.get((height / 4) * vRowStride + (width / 4) * vPixelStride).toInt() and 0xFF
                Log.d(TAG, "🔬 原始平面: Y[min=$yMin,max=$yMax,avg=${ySum / yN}] U[mid=$uMid] V[mid=$vMid], " +
                        "stride Y=$yRowStride/${yPixelStride} U=$uRowStride/${uPixelStride} V=$vRowStride/${vPixelStride}")
            }

            for (dy in 0 until INPUT_SIZE) {
                val ly = dy - offsetY  // letterbox 内坐标
                val inY = ly in 0 until scaledH
                val srcY = (ly * invScale).toInt().coerceIn(0, height - 1)
                val uvRow = (srcY / 2).coerceAtMost(height / 2 - 1)
                val yRowOffset = srcY * yRowStride
                val uRowOffset = uvRow * uRowStride
                val vRowOffset = uvRow * vRowStride
                for (dx in 0 until INPUT_SIZE) {
                    val lx = dx - offsetX
                    if (!inY || lx !in 0 until scaledW) {
                        rgbArray[dy * INPUT_SIZE + dx] = padColor  // padding 区域填 114 灰
                        continue
                    }
                    val srcX = (lx * invScale).toInt().coerceIn(0, width - 1)
                    val uvCol = (srcX / 2).coerceAtMost(width / 2 - 1)

                    // 按各自 plane 的 stride 索引（backup 写死 pixelStride=2/rowStride=width/2 在带 padding 的真机上会错位）
                    val yVal = (yBuf.get(yRowOffset + srcX * yPixelStride).toInt() and 0xFF)
                    val uVal = (uBuf.get(uRowOffset + uvCol * uPixelStride).toInt() and 0xFF) - 128
                    val vVal = (vBuf.get(vRowOffset + uvCol * vPixelStride).toInt() and 0xFF) - 128

                    // BT.601 limited-range: Y∈[16,235], U/V∈[16,240]
                    val yf = 1.164f * (yVal - 16)
                    val r = (yf + 1.596f * vVal).toInt().coerceIn(0, 255)
                    val g = (yf - 0.391f * uVal - 0.813f * vVal).toInt().coerceIn(0, 255)
                    val b = (yf + 2.018f * uVal).toInt().coerceIn(0, 255)

                    rgbArray[dy * INPUT_SIZE + dx] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
                }
            }
        } else {
            // 回退：非 YUV_420_888 时退回灰度路径，保证不崩
            Log.w(TAG, "⚠️ 图像非 YUV_420_888，回退灰度 Y 平面路径")
            val yPlane = mediaImage.planes[0]
            val yBuf = yPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixelStride = yPlane.pixelStride
            for (dy in 0 until INPUT_SIZE) {
                val ly = dy - offsetY
                val inY = ly in 0 until scaledH
                val srcY = (ly * invScale).toInt().coerceIn(0, height - 1)
                val yRowOffset = srcY * yRowStride
                for (dx in 0 until INPUT_SIZE) {
                    val lx = dx - offsetX
                    if (!inY || lx !in 0 until scaledW) {
                        rgbArray[dy * INPUT_SIZE + dx] = padColor
                        continue
                    }
                    val srcX = (lx * invScale).toInt().coerceIn(0, width - 1)
                    val yValue = yBuf.get(yRowOffset + srcX * yPixelStride).toInt() and 0xFF
                    rgbArray[dy * INPUT_SIZE + dx] = 0xFF000000.toInt() or (yValue shl 16) or (yValue shl 8) or yValue
                }
            }
        }

        bitmap.setPixels(rgbArray, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

        // === 保存调试图（前 3 次）===
        if (debugCount < 3) {
            debugCount++
            try {
                val f = File(context.cacheDir, "debug_input_$debugCount.jpg")
                FileOutputStream(f).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                // 分别统计 R/G/B 均值：彩色转换后三通道应不再相等
                var sumR = 0L; var sumG = 0L; var sumB = 0L
                for (rgb in rgbArray) {
                    sumR += (rgb shr 16 and 0xFF).toLong()
                    sumG += (rgb shr 8 and 0xFF).toLong()
                    sumB += (rgb and 0xFF).toLong()
                }
                val n = rgbArray.size
                Log.d(TAG, "🖼 调试图已存: ${f.absolutePath}, 尺寸=${bitmap.width}x${bitmap.height}, " +
                        "均值 R=${String.format("%.1f", sumR.toDouble()/n)} G=${String.format("%.1f", sumG.toDouble()/n)} B=${String.format("%.1f", sumB.toDouble()/n)}, " +
                        "彩色=${canConvertColor}")
            } catch (e: Exception) {
                Log.e(TAG, "保存调试图失败", e)
            }
        }

        return bitmap
    }

    /**
     * 释放资源
     */
    fun close() {
        job.cancel()
        interpreter?.close()
        interpreter = null
    }

    /** 当前是否正在检测 */
    val isBusy: Boolean get() = isDetecting
}
