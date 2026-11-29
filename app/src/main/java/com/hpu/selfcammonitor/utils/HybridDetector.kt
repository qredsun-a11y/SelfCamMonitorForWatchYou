package com.hpu.selfcammonitor.utils

import android.content.Context
import kotlin.math.min
import androidx.camera.core.ImageProxy
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** 叠加用的框，坐标已经映射到 MJPEG JPEG 像素空间（含旋转） */
data class OverlayBox(
    val x1: Int, val y1: Int, val x2: Int, val y2: Int,
    val label: String, val confidence: Float
)

/** 带时间戳的检测快照；jpegWidth/jpegHeight 为旋转后的 JPEG 尺寸 */
data class DetectionSnapshot(
    val boxes: List<OverlayBox>,
    val detectedAtMs: Long,
    val jpegWidth: Int,
    val jpegHeight: Int
)

/** 新快照产出监听（录像时间轴收集框用） */
fun interface SnapshotListener {
    fun onSnapshot(snapshot: DetectionSnapshot)
}

/**
 * 把 640x640 letterbox 空间的框逆映射回 JPEG 像素坐标。
 * 先反 letterbox 得到源图坐标，再按 rotation 旋转（与 MJPEGStreamer.rotateNv21 一致）。
 */
internal fun mapDetectionsToJpeg(
    detections: List<DetectionResult>,
    srcWidth: Int, srcHeight: Int, rotation: Int,
    jpegWidth: Int, jpegHeight: Int
): List<OverlayBox> {
    val scale = min(640f / srcWidth, 640f / srcHeight)
    val scaledW = (srcWidth * scale).toInt()
    val scaledH = (srcHeight * scale).toInt()
    val offsetX = (640 - scaledW) / 2f
    val offsetY = (640 - scaledH) / 2f

    fun mapPoint(x: Int, y: Int): Pair<Float, Float> {
        val lx = (x - offsetX) / scale
        val ly = (y - offsetY) / scale
        return when (rotation % 360) {
            90 -> (srcHeight - ly) to lx
            180 -> (srcWidth - lx) to (srcHeight - ly)
            270 -> ly to (srcWidth - lx)
            else -> lx to ly
        }
    }

    return detections.map { d ->
        val (ax, ay) = mapPoint(d.x1, d.y1)
        val (bx, by) = mapPoint(d.x2, d.y2)
        OverlayBox(
            x1 = minOf(ax, bx).toInt().coerceIn(0, jpegWidth),
            y1 = minOf(ay, by).toInt().coerceIn(0, jpegHeight),
            x2 = maxOf(ax, bx).toInt().coerceIn(0, jpegWidth),
            y2 = maxOf(ay, by).toInt().coerceIn(0, jpegHeight),
            label = d.className,
            confidence = d.confidence
        )
    }
}

/**
 * 混合检测器：帧差预检测 + YOLO 确认（方案 B）
 * 
 * 逻辑：
 * 1. 快速帧差检测（MotionDetector）判断是否有运动
 * 2. 有运动时，异步触发 YOLO 检测确认目标类别
 * 3. 只有检测到目标类别（person 等）才触发录像/报警
 * 4. 支持灵敏度配置和目标类别过滤
 */
class HybridDetector(private val context: Context) {

    companion object {
        private const val TAG = "HybridDetector"
        
        // 默认配置
        private const val DEFAULT_MOTION_SENSITIVITY = 50  // 0-100，越小越敏感
        private const val DEFAULT_CONFIDENCE_THRESHOLD = 0.5f
        private const val DEFAULT_IOU_THRESHOLD = 0.45f
        
        // 默认目标类别：本项目只支持这 7 类（person/bird/cat/dog/horse/sheep/cow），
        // 类别名单以 ObjectDetector.ALL_CLASS_NAMES 为唯一来源。
        // 实际运行路径由设置页配置经 setTargetClasses() 覆盖，此处仅作兜底。
        private val DEFAULT_TARGET_CLASSES = setOf(0, 14, 15, 16, 17, 18, 19)
    }

    // 子检测器
    private val motionDetector = MotionDetector()
    private val objectDetector = ObjectDetector(context)
    
    // 配置
    @Volatile
    private var motionSensitivity = DEFAULT_MOTION_SENSITIVITY
    
    @Volatile
    private var targetClasses: Set<Int> = DEFAULT_TARGET_CLASSES
    
    @Volatile
    private var confidenceThreshold = DEFAULT_CONFIDENCE_THRESHOLD
    
    @Volatile
    private var iouThreshold = DEFAULT_IOU_THRESHOLD

    // YOLO 常驻推理开关：录像期间开启。
    // 原先只在 `if (hasMotion)` 时推理，静止目标永远不产出快照 → 录像里没有框。
    // 开启后即使画面静止也持续推理、持续产出快照，让框覆盖整段录像。
    @Volatile
    private var yoloAlwaysOn = false
    
    // 检测状态
    @Volatile
    private var lastMotionTime = 0L
    
    @Volatile
    private var lastYoloTime = 0L
    
    @Volatile
    private var lastDetections: List<DetectionResult> = emptyList()

    // 供 MJPEG header / 本地预览叠加使用的快照（含时间戳，消费端按 TTL 显示）
    @Volatile
    private var detectionSnapshot: DetectionSnapshot? = null

    private val snapshotListeners = CopyOnWriteArrayList<SnapshotListener>()

    fun addSnapshotListener(listener: SnapshotListener) {
        if (listener !in snapshotListeners) snapshotListeners.add(listener)
    }

    fun removeSnapshotListener(listener: SnapshotListener) {
        snapshotListeners.remove(listener)
    }

    private fun publishSnapshot(snapshot: DetectionSnapshot) {
        detectionSnapshot = snapshot
        for (listener in snapshotListeners) {
            try {
                listener.onSnapshot(snapshot)
            } catch (e: Exception) {
                Log.e(TAG, "快照监听异常", e)
            }
        }
    }

    fun getDetectionSnapshot(): DetectionSnapshot? = detectionSnapshot

    /** 分辨率/帧率/镜头变更导致相机重新绑定时调用，避免旧尺寸框映射到新画面 */
    fun clearDetectionSnapshot() { detectionSnapshot = null; lastDetections = emptyList() }

    // 协程作用域
    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Default + job)

    // YOLO 是否正在飞行中：detect() 是同步方法、不维护 ObjectDetector.isDetecting，
    // 故在此层用原子标志防重入，避免每帧 launch 一个协程导致推理并发堆叠
    private val yoloInFlight = AtomicBoolean(false)
    

    init {
        motionDetector.setSensitivity(motionSensitivity)
        pushThresholds()
    }

    /**
     * 暗光增强开关：暗环境下自动提亮输入，提升模型置信度
     * （实测同一场景：正常光照 objectness 峰值 0.64，暗光仅 0.11~0.15）
     */
    fun setDarkBoostEnabled(enabled: Boolean) {
        objectDetector.setDarkBoostEnabled(enabled)
    }

    /**
     * 设置运动检测灵敏度
     * @param value 0-100，数值越小越敏感
     */
    fun setMotionSensitivity(value: Int) {
        motionSensitivity = value.coerceIn(0, 100)
        motionDetector.setSensitivity(motionSensitivity)
    }

    /**
     * 设置目标类别过滤
     * @param classes 目标类别 ID 集合（COCO 索引）
     *
     * 同时下推到 ObjectDetector：类别筛选必须在 argmax 之前完成，
     * 否则模型把人脸判成 dog 时，用户只要 person 就会「检出却没框」。
     */
    fun setTargetClasses(classes: Set<Int>) {
        targetClasses = classes
        objectDetector.setCandidateClasses(classes)
        Log.i(TAG, "目标类别已更新: ${classes.joinToString(", ") { ObjectDetector.ALL_CLASS_NAMES[it] ?: it.toString() }}")
    }

    /**
     * 设置 YOLO 常驻推理
     *
     * 作用域：录像期间（CameraService 依据「是否存在活跃录像时间轴」同步）。
     * 开启后即使画面无帧差运动也持续推理并产出快照，使静止目标在录像中同样有框。
     * 未录像时不开启 —— 触发录像仍必须同时满足「有运动 + 有目标」，
     * 避免静止画面被误判为有目标而误启动录像。
     */
    fun setYoloAlwaysOn(enabled: Boolean) {
        if (yoloAlwaysOn != enabled) {
            yoloAlwaysOn = enabled
            Log.i(TAG, "YOLO 常驻推理: $enabled")
        }
    }

    /**
     * 设置置信度阈值（并推送到 ObjectDetector，修复原先存了不用导致设置不生效的 bug）
     */
    fun setConfidenceThreshold(threshold: Float) {
        confidenceThreshold = threshold.coerceIn(0.01f, 0.95f)
        pushThresholds()
    }

    /**
     * 设置 IoU 阈值（并推送到 ObjectDetector，供 NMS 使用）
     */
    fun setIouThreshold(threshold: Float) {
        iouThreshold = threshold.coerceIn(0.05f, 0.95f)
        pushThresholds()
    }

    /** 把当前两个阈值同步给真正执行推理的 ObjectDetector */
    private fun pushThresholds() {
        objectDetector.setThresholds(confidenceThreshold, iouThreshold)
    }

    /**
     * 核心检测入口：帧差预检测（每帧）+ YOLO 确认（有运动即触发，冷却=0）
     *
     * 设计要点（配合"目标触发→持续录像→无运动/超时停止"逻辑）：
     * - 帧差每帧同步执行，hasMotion 是"是否还在运动"的实时信号，用于录像停止判定
     * - 有运动且 YOLO 空闲就异步触发一次目标检测（不做无谓的 reset 参考帧，
     *   否则静止场景会因参考帧被清空而反复假触发，录像永远停不下来）
     * - 每帧都回调 (hasMotion, 最近一次目标检测结果)，让调用方据此决定录像启停
     *
     * @param onResult 回调：(hasMotion, detections)
     *                 hasMotion = 当前帧帧差是否检测到运动
     *                 detections = 最近一次 YOLO 确认到的目标类别（可能来自前几帧的异步结果）
     */
    fun detect(imageProxy: ImageProxy, onResult: (Boolean, List<DetectionResult>) -> Unit) {
        // 1. 每帧同步帧差预检测（极低开销）
        val hasMotion = motionDetector.detectMotion(imageProxy)
        val now = System.currentTimeMillis()

        if (hasMotion || yoloAlwaysOn) {
            lastMotionTime = now

            // 2. 有运动（或录像期间常驻）+ YOLO 空闲 → 立即触发一次异步目标检测（冷却=0）
            //    用 compareAndSet 原子占位：只有抢到标志的帧才 launch，推理结束在 finally 释放，
            //    杜绝每帧堆积协程（ObjectDetector.isBusy 对同步 detect() 无效）
            //    常驻模式下即使画面静止也推理：静止目标同样要出框，录像才有完整的框覆盖。
            if (yoloInFlight.compareAndSet(false, true)) {
                lastYoloTime = now
                // 捕获几何信息：异步结果回来时 imageProxy 已 close，且旋转由 MJPEG 在 NV21 层完成
                val srcW = imageProxy.width
                val srcH = imageProxy.height
                val rotation = imageProxy.imageInfo.rotationDegrees
                val bitmap = objectDetector.createDetectionBitmap(imageProxy)
                if (bitmap != null) {
                    scope.launch {
                        try {
                            val yoloResults = objectDetector.detect(bitmap)
                            val filtered = yoloResults.filter { it.classId in targetClasses }
                            lastDetections = filtered
                            val jpegW = if (rotation == 90 || rotation == 270) srcH else srcW
                            val jpegH = if (rotation == 90 || rotation == 270) srcW else srcH
                            publishSnapshot(
                                DetectionSnapshot(
                                    boxes = mapDetectionsToJpeg(filtered, srcW, srcH, rotation, jpegW, jpegH),
                                    detectedAtMs = System.currentTimeMillis(),
                                    jpegWidth = jpegW,
                                    jpegHeight = jpegH
                                )
                            )
                            if (filtered.isNotEmpty()) {
                                Log.i(TAG, "✅ YOLO 确认目标: ${filtered.joinToString(", ")}")
                            } else {
                                Log.w(TAG, "⚠️ YOLO 未匹配目标类别 (targetClasses=$targetClasses)")
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "❌ YOLO 检测异常", e)
                        } finally {
                            bitmap.recycle()
                            yoloInFlight.set(false)
                        }
                    }
                } else {
                    yoloInFlight.set(false)
                }
            }
        }

        // 3. 每帧回调当前运动状态 + 最近一次目标结果
        //    - 未录像时：hasMotion && detections 非空 → 启动录像
        //    - 录像中：!hasMotion → 停止录像
        //    常驻模式下（录像进行中）即使本帧无运动也回传最近检测结果，
        //    让调用方知道「目标仍在画面里」；但录像启停判定仍只看 hasMotion，语义不变。
        onResult(hasMotion, if (hasMotion || yoloAlwaysOn) lastDetections else emptyList())
    }

    /**
     * 仅使用 YOLO 检测（不做帧差预检）
     * 用于需要完整检测结果的场景
     */
    fun detectYoloOnly(imageProxy: ImageProxy, onResult: (List<DetectionResult>) -> Unit) {
        if (!yoloInFlight.compareAndSet(false, true)) {
            onResult(emptyList())
            return
        }
        
        val srcW = imageProxy.width
        val srcH = imageProxy.height
        val rotation = imageProxy.imageInfo.rotationDegrees
        val bitmap = objectDetector.createDetectionBitmap(imageProxy)
        if (bitmap != null) {
            scope.launch {
                try {
                    val results = objectDetector.detect(bitmap)
                    val filtered = results.filter { it.classId in targetClasses }
                    lastDetections = filtered
                    val jpegW = if (rotation == 90 || rotation == 270) srcH else srcW
                    val jpegH = if (rotation == 90 || rotation == 270) srcW else srcH
                    publishSnapshot(
                        DetectionSnapshot(
                            boxes = mapDetectionsToJpeg(filtered, srcW, srcH, rotation, jpegW, jpegH),
                            detectedAtMs = System.currentTimeMillis(),
                            jpegWidth = jpegW,
                            jpegHeight = jpegH
                        )
                    )
                    onResult(filtered)
                } catch (e: Exception) {
                    Log.e(TAG, "❌ YOLO 检测异常", e)
                    onResult(emptyList())
                } finally {
                    bitmap.recycle()
                    yoloInFlight.set(false)
                }
            }
        } else {
            yoloInFlight.set(false)
            onResult(emptyList())
        }
    }

    /**
     * 仅执行帧差运动检测（不触发 YOLO）
     * 用于 YOLO 禁用时的回退模式
     */
    fun detectMotionOnly(imageProxy: ImageProxy): Boolean {
        return motionDetector.detectMotion(imageProxy)
    }

    /**
     * 获取内部运动检测器（用于高级控制）
     */
    fun getMotionDetector(): MotionDetector = motionDetector

    /**
     * 重置所有检测器状态
     */
    fun reset() {
        motionDetector.reset()
        lastDetections = emptyList()
        detectionSnapshot = null
        lastMotionTime = 0
        lastYoloTime = 0
    }

    /**
     * 获取最后一次检测结果
     */
    fun getLastDetections(): List<DetectionResult> = lastDetections

    /**
     * 释放资源
     */
    fun close() {
        job.cancel()
        // 等待在飞的推理协程（含 publishSnapshot 回调链）协作式退出后再释放底层解释器：
        // job.cancel() 不会打断正在执行的 detect()，立即 close 会让上层回调在解释器
        // 已关闭后继续跑（结果静默丢失 / 状态不一致）。底层 ObjectDetector 已用
        // inferenceLock 串行化 native 调用，这里补的是上层执行顺序；带超时兜底，
        // 避免个别阻塞任务把 onDestroy 卡住。
        try {
            runBlocking {
                withTimeout(2000L) { job.join() }
            }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "等待推理协程退出超时，继续释放")
        } catch (e: Exception) {
            Log.w(TAG, "等待推理协程退出异常", e)
        }
        objectDetector.close()
    }
    
    /** 当前是否正在进行 YOLO 检测 */
    val isYoloBusy: Boolean get() = yoloInFlight.get()
    
    /** 最后检测到运动的时间 */
    val lastMotionDetectedTime: Long get() = lastMotionTime
    
    /** 最后运行 YOLO 的时间 */
    val lastYoloRunTime: Long get() = lastYoloTime
}