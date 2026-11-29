package com.hpu.selfcammonitor.ui

import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.service.CameraService
import com.hpu.selfcammonitor.utils.FileSizeFormatter
import com.hpu.selfcammonitor.utils.MJPEGStreamer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 本地预览页：监控手机本机查看摄像头画面。
 *
 * 实现方式（方案 C）：进程内直接订阅服务编码循环产出的 JPEG 帧，
 * 不走 HTTP、不做认证、不加相机用例（零额外相机/帧率成本）。
 * 解码限速 10fps——"看一眼画面"足够，避免占用主线程。
 *
 * HUD 信息层：REC/模式/实际帧率/存储剩余/时间码，全部来自现有状态，零新增采集链路。
 * 适配全面屏与非全面屏：不隐藏状态栏，HUD 通过 window insets 避开状态栏/刘海。
 */
class PreviewActivity : AppCompatActivity() {

    companion object {
        private const val MIN_DECODE_INTERVAL_MS = 100L  // 10fps 上限
        private const val NO_FRAME_TIMEOUT_MS = 2500L    // 超时提示阈值
        private const val STORAGE_REFRESH_MS = 10_000L   // 存储信息刷新间隔
    }

    private lateinit var ivPreview: ImageView
    private lateinit var detectionOverlay: DetectionOverlayView
    private lateinit var tvRec: TextView
    private lateinit var tvMode: TextView
    private lateinit var tvClock: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvStorage: TextView
    private lateinit var tvWindowBanner: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val latestFrame = AtomicReference<ByteArray?>(null)
    // 帧头携带的叠加框信息：与 latestFrame 同帧更新，解码后一并绘制
    private data class OverlayInfo(val json: String?, val detectedAt: Long, val size: String?)
    private val latestOverlay = AtomicReference<OverlayInfo?>(null)
    @Volatile
    private var decodeScheduled = false
    @Volatile
    private var lastFrameArrival = 0L
    private var lastDecodeAt = 0L

    // 横幅三态：服务未运行 > 无画面 > 非监控时段。独立标志，由 refreshBanner 统一裁决显示
    private var bannerServiceMissing = false
    private var bannerNoFrame = false
    private var bannerOutOfWindow = false

    // 页面活跃标志（onStart~onStop）：所有后台回调回主线程前统一判断，
    // 避免页面停止/销毁后仍更新已不可见的 View，也阻止 ticker 自我循环复活
    @Volatile
    private var pageActive = false

    // 帧率统计：监听回调线程计数，每秒结算一次显示
    private val frameCounter = AtomicInteger(0)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    // 编码线程回调：只存最新帧 + 调度一次解码，天然丢帧（旧帧被覆盖）
    private val frameListener = object : MJPEGStreamer.FrameListener {
        override fun onFrame(jpeg: ByteArray) {
            latestFrame.set(jpeg)
            lastFrameArrival = System.currentTimeMillis()
            frameCounter.incrementAndGet()
            scheduleDecode()
        }

        override fun onFrameWithOverlay(jpeg: ByteArray, boxJson: String?, detectedAtMs: Long, boxSize: String?) {
            latestOverlay.set(OverlayInfo(boxJson, detectedAtMs, boxSize))
            onFrame(jpeg)
        }
    }

    // 每秒结算：时钟 + 帧率 + REC/模式/时间窗状态
    private val hudTicker = object : Runnable {
        override fun run() {
            if (!pageActive) return
            tvClock.text = timeFmt.format(Date())
            tvFps.text = "${frameCounter.getAndSet(0)} fps"

            val service = CameraService.instance
            if (service != null) {
                tvMode.text = service.hudModeLabel
                tvRec.visibility = if (service.hudRecording) View.VISIBLE else View.GONE
                bannerServiceMissing = false
                bannerOutOfWindow = !service.hudWithinWindow
            } else {
                bannerServiceMissing = true
                bannerOutOfWindow = false
            }
            refreshBanner()
            mainHandler.postDelayed(this, 1000)
        }
    }

    // 存储剩余：低频刷新（后台线程 StatFs，不占主线程）
    private val storageTicker = object : Runnable {
        override fun run() {
            if (!pageActive) return
            Thread {
                val free = try {
                    StatFs(getExternalFilesDir(null)?.absolutePath).availableBytes
                } catch (_: Exception) {
                    null
                }
                if (pageActive) {
                    val text = free?.let { "剩余 ${FileSizeFormatter.format(it)}" } ?: "剩余 --"
                    runOnUiThread {
                        if (pageActive && !isFinishing && !isDestroyed) tvStorage.text = text
                    }
                }
            }.start()
            mainHandler.postDelayed(this, STORAGE_REFRESH_MS)
        }
    }

    private val noFrameCheck = object : Runnable {
        override fun run() {
            if (!pageActive) return
            // 无帧状态随每秒 tick 更新；恢复收帧后自动清除，不再是一次性提示
            bannerNoFrame = lastFrameArrival > 0L &&
                    System.currentTimeMillis() - lastFrameArrival > NO_FRAME_TIMEOUT_MS
            refreshBanner()
            mainHandler.postDelayed(this, NO_FRAME_TIMEOUT_MS)
        }
    }

    // 解码调度的两个 Runnable 改为具名字段，onStop 可一并从主线程队列移除，
    // 避免页面停止后仍被调度并访问 ivPreview / detectionOverlay
    private val decodeDeferred = Runnable { if (pageActive) doDecode() }
    private val decodeDispatch = Runnable {
        decodeScheduled = false
        if (pageActive) {
            val now = SystemClock.uptimeMillis()
            val elapsed = now - lastDecodeAt
            if (elapsed < MIN_DECODE_INTERVAL_MS) {
                mainHandler.postDelayed(decodeDeferred, MIN_DECODE_INTERVAL_MS - elapsed)
            } else {
                doDecode()
            }
        }
    }

    /** 按优先级裁决横幅显示：服务未运行 > 无画面 > 非监控时段 > 隐藏 */
    private fun refreshBanner() {
        val text = when {
            bannerServiceMissing -> "监控服务未运行"
            bannerNoFrame -> "无画面：请确认监控运行中，且已开启 MJPEG 推流"
            bannerOutOfWindow -> "当前为非监控时段，画面可能暂停"
            else -> null
        }
        if (text == null) {
            tvWindowBanner.visibility = View.GONE
        } else {
            tvWindowBanner.text = text
            tvWindowBanner.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview)
        title = "实时画面"
        // 查看监控时保持屏幕常亮
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 状态栏沿用应用主题（primary_dark），与其他页面一致；
        // 内容自动布局在状态栏下方，全面屏/非全面屏均正常

        ivPreview = findViewById(R.id.ivPreview)
        detectionOverlay = findViewById(R.id.detectionOverlay)
        tvRec = findViewById(R.id.tvRec)
        tvMode = findViewById(R.id.tvMode)
        tvClock = findViewById(R.id.tvClock)
        tvFps = findViewById(R.id.tvFps)
        tvStorage = findViewById(R.id.tvStorage)
        tvWindowBanner = findViewById(R.id.tvWindowBanner)
    }

    override fun onStart() {
        super.onStart()
        pageActive = true
        val service = CameraService.instance
        if (service == null) {
            bannerServiceMissing = true
            bannerNoFrame = false
            bannerOutOfWindow = false
            refreshBanner()
            return
        }
        bannerServiceMissing = false
        service.addPreviewListener(frameListener)
        mainHandler.post(hudTicker)
        mainHandler.post(storageTicker)
        mainHandler.postDelayed(noFrameCheck, NO_FRAME_TIMEOUT_MS)
    }

    override fun onStop() {
        super.onStop()
        pageActive = false
        decodeScheduled = false
        mainHandler.removeCallbacks(hudTicker)
        mainHandler.removeCallbacks(storageTicker)
        mainHandler.removeCallbacks(noFrameCheck)
        mainHandler.removeCallbacks(decodeDispatch)
        mainHandler.removeCallbacks(decodeDeferred)
        CameraService.instance?.removePreviewListener(frameListener)
    }

    private fun scheduleDecode() {
        if (!pageActive || decodeScheduled) return
        decodeScheduled = true
        mainHandler.post(decodeDispatch)
    }

    private fun doDecode() {
        val bytes = latestFrame.getAndSet(null) ?: return
        val overlay = latestOverlay.getAndSet(null)
        lastDecodeAt = SystemClock.uptimeMillis()
        try {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            ivPreview.setImageBitmap(bmp)
            if (overlay != null) {
                detectionOverlay.update(overlay.json, overlay.detectedAt, bmp.width, bmp.height)
            } else {
                detectionOverlay.clear()
            }
        } catch (_: Exception) {
        }
    }
}
