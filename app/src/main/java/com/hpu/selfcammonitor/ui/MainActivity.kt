package com.hpu.selfcammonitor.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.StatFs
import android.graphics.Rect
import android.content.res.ColorStateList
import android.view.TouchDelegate
import android.provider.Settings
import android.text.Spannable
import android.view.View
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import com.hpu.selfcammonitor.service.CameraService
import com.hpu.selfcammonitor.service.WebService
import com.hpu.selfcammonitor.utils.FileSizeFormatter
import com.hpu.selfcammonitor.utils.SettingsRepository
import com.hpu.selfcammonitor.utils.ToastUtil
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.ui.recordings.RecordingsActivity
import com.hpu.selfcammonitor.ui.settings.SettingsActivity

class MainActivity : AppCompatActivity() {

    private lateinit var tvIpAddress: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvCameraFacing: TextView
    private lateinit var tvResolution: TextView
    private lateinit var switchMjpeg: SwitchMaterial
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var tvStorage: TextView
    private lateinit var tvFps: TextView
    private lateinit var btnViewRecordings: Button
    private lateinit var btnPreview: Button

    private lateinit var switchContinuous: SwitchCompat

    private lateinit var switchMotion: SwitchCompat

    // 记录上次返回键按下的时间
    private var lastBackPressedTime = 0L

    // 权限请求启动器（处理多个权限）
    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val cameraGranted = permissions[Manifest.permission.CAMERA] ?: false
            if (cameraGranted) {
                // 通知权限：Android 13+ 未授予时前台服务通知不显示，提示但不阻断启动
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    permissions[Manifest.permission.POST_NOTIFICATIONS] == false) {
                    ToastUtil.show(this, "建议授予通知权限，否则通知栏看不到监控状态", longDuration = true)
                }
                // 录音权限非强制：未授予时录像不含音频
                if (permissions[Manifest.permission.RECORD_AUDIO] == false) {
                    ToastUtil.show(this, "未授予录音权限，录像将不含音频")
                }
                startCameraService()
            } else {
                ToastUtil.show(this, "需要相机权限才能运行")
            }
        }

    // 接收服务状态广播
    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == "com.hpu.selfcammonitor.SERVICE_STATUS") {
                val ip = intent.getStringExtra("ip") ?: "未知"
                val running = intent.getBooleanExtra("running", false)
                val facing = intent.getIntExtra("camera_facing", 0)
                val resolution = intent.getStringExtra("resolution") ?: "--"
                tvIpAddress.text = "IP 地址: $ip"
                tvCameraFacing.text = "摄像头: ${if (facing == 1) "前置" else "后置"}"
                tvResolution.text = "分辨率: $resolution"
                updateUI(running)
            }
        }
    }

    // 接收帧率更新广播
    private val fpsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == "com.hpu.selfcammonitor.FPS_UPDATE") {
                val fps = intent.getIntExtra("fps", 0)
                tvFps.text = "帧率: $fps fps"
            }
        }
    }

    // 录像失败（如磁盘写满）标记：置红"录像存储"显示；可用空间恢复后自动解除
    private var storageFull = false
    private val storageFullThresholdBytes = 64L * 1024 * 1024

    // 接收录像失败广播（磁盘满等），将存储显示标红
    private val recordErrorReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == "com.hpu.selfcammonitor.RECORD_ERROR") {
                storageFull = true
                updateStorageInfo()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 配置服务：HTTP(:8080) 随 App 打开即常驻，不依赖监控服务是否运行。
        // 从前台 Activity 启动，可正常拉起前台服务。
        startWebService()

        // 绑定视图
        tvIpAddress = findViewById(R.id.tvIpAddress)
        tvStatus = findViewById(R.id.tvStatus)
        tvCameraFacing = findViewById(R.id.tvCameraFacing)
        tvResolution = findViewById(R.id.tvResolution)
        switchMjpeg = findViewById(R.id.switchMjpeg)

        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        tvStorage = findViewById(R.id.tvStorage)
        tvFps = findViewById(R.id.tvFps)
        btnViewRecordings = findViewById(R.id.btnViewRecordings)
        btnPreview = findViewById(R.id.btnPreview)

        // 本机查看监控画面：进程内共享编码帧，不走 HTTP/认证
        // 按钮仅在"服务运行 + MJPEG 推流开启"时可见（见 updateUI / switchMjpeg 监听），无需点击校验
        btnPreview.setOnClickListener {
            startActivity(Intent(this, PreviewActivity::class.java))
        }
        // 预览是小胶囊按钮，视觉尺寸不变，用 TouchDelegate 把点击热区扩到 48dp
        btnPreview.post {
            val target = btnPreview
            val parent = target.parent as? android.view.View ?: return@post
            val rect = Rect()
            target.getHitRect(rect)
            val extra = ((48 * resources.displayMetrics.density) - rect.height()) / 2
            if (extra > 0) {
                rect.top -= extra.toInt()
                rect.bottom += extra.toInt()
                parent.touchDelegate = TouchDelegate(rect, target)
            }
        }

        switchContinuous = findViewById(R.id.switch_continuous)
        switchMotion = findViewById(R.id.switch_motion)


        // 恢复开关状态
        switchMjpeg.isChecked = SettingsRepository.get(this, "mjpeg_enabled") as? Boolean ?: true

        // 启动按钮
        btnStart.setOnClickListener {
            if (hasRequiredPermissions()) {
                requestIgnoreBatteryOptimizations()
                startCameraService()
            } else {
                requestRequiredPermissions()
            }
        }

        // 停止按钮
        btnStop.setOnClickListener {
            stopCameraService()
        }

        // 开关监听：保存设置并通知服务
        switchMjpeg.setOnCheckedChangeListener { _, isChecked ->
            SettingsRepository.patch(this, "mjpeg_enabled", isChecked)
            // 查看画面按钮依赖推流产帧：开关切换时即时联动可见性
            btnPreview.visibility =
                if (isChecked && CameraService.isRunning) View.VISIBLE else View.GONE
        }

        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // 加载保存的录像模式
        val savedMode = SettingsRepository.get(this, "record_mode") as? Int
            ?: CameraService.Companion.MODE_PREVIEW_ONLY
        when (savedMode) {
            CameraService.Companion.MODE_CONTINUOUS -> {
                switchContinuous.isChecked = true
                switchMotion.isChecked = false
            }
            CameraService.Companion.MODE_MOTION_TRIGGERED -> {
                switchContinuous.isChecked = false
                switchMotion.isChecked = true
            }
            else -> {
                switchContinuous.isChecked = false
                switchMotion.isChecked = false
            }
        }

        // 设置互斥监听
        switchContinuous.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (switchMotion.isChecked) switchMotion.isChecked = false
                saveAndNotifyMode(CameraService.Companion.MODE_CONTINUOUS)
            } else {
                // 如果两个都关闭，则为预览模式
                if (!switchMotion.isChecked) {
                    saveAndNotifyMode(CameraService.Companion.MODE_PREVIEW_ONLY)
                }
            }
        }

        switchMotion.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (switchContinuous.isChecked) switchContinuous.isChecked = false
                saveAndNotifyMode(CameraService.Companion.MODE_MOTION_TRIGGERED)
            } else {
                if (!switchContinuous.isChecked) {
                    saveAndNotifyMode(CameraService.Companion.MODE_PREVIEW_ONLY)
                }
            }
        }

        // 查看录像按钮
        btnViewRecordings.setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }

        // 注册服务状态广播（RECEIVER_NOT_EXPORTED：仅接收本应用内广播）
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter("com.hpu.selfcammonitor.SERVICE_STATUS"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // 注册帧率更新广播
        ContextCompat.registerReceiver(
            this,
            fpsReceiver,
            IntentFilter("com.hpu.selfcammonitor.FPS_UPDATE"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // 注册录像失败广播（磁盘满等，用于存储显示标红）
        ContextCompat.registerReceiver(
            this,
            recordErrorReceiver,
            IntentFilter("com.hpu.selfcammonitor.RECORD_ERROR"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // 初始UI状态
        updateUI(isServiceRunning())
        updateStorageInfo()

        // 使用 OnBackPressedDispatcher 处理返回键（兼容 Android 13+）
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val currentTime = System.currentTimeMillis()
                if (currentTime - lastBackPressedTime < 2000) {
                    // 2秒内连续按两次，将应用退到后台（相当于回到桌面）
                    moveTaskToBack(true)
                } else {
                    // 第一次按下，显示提示
                    ToastUtil.show(this@MainActivity, "再按一次返回桌面")
                    lastBackPressedTime = currentTime
                }
            }
        })
    }

    // 辅助方法：保存模式并发送广播（走 Repository 统一校验）
    private fun saveAndNotifyMode(mode: Int) {
        SettingsRepository.patch(this, "record_mode", mode)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(statusReceiver)
        unregisterReceiver(fpsReceiver)
        unregisterReceiver(recordErrorReceiver)
        storageExecutor.shutdownNow()
    }

    // ---------- 权限相关 ----------
    // 只把相机权限作为启动的必要条件：录音未授权时录像降级为无声，
    // 若两者都强制，用户永久拒绝录音后将无法启动监控
    private fun hasRequiredPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        val permissions = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            permissions.add(Manifest.permission.RECORD_AUDIO)
        }
        // Android 13+ 需运行时请求通知权限，否则前台服务通知不显示
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissionLauncher.launch(permissions.toTypedArray())
    }

    // ---------- 电池优化 ----------
    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                try {
                    startActivity(intent)
                } catch (e: Exception) {
                    ToastUtil.show(this, "请手动在设置中忽略电池优化", longDuration = true)
                }
            }
        }
    }

    // ---------- 服务控制 ----------
    private fun startWebService() {
        val intent = Intent(this, WebService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun startCameraService() {
        val intent = Intent(this, CameraService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        ToastUtil.show(this, "服务已启动")
        updateUI(true)
    }

    private fun stopCameraService() {
        // 优雅停止：发 ACTION_STOP 让服务先停录、等录像 Finalize 与烙框转码落地，
        // 再由服务自行 stopSelf()。直接 stopService() 会立刻 onDestroy → unbindAll()，
        // 相机被硬拆导致正在录制的最后一段拿不到正常 Finalize，
        // 用户侧表现为"停止监控后最后一段丢失"。
        val intent = Intent(this, CameraService::class.java).apply {
            action = CameraService.ACTION_STOP
        }
        // 服务未在运行时无需发指令（发过去反而会拉起一个新实例），这里直接忽略即可
        if (CameraService.isRunning) {
            try {
                // 用 startService 而非 startForegroundService：服务已在前台运行，
                // startForegroundService 会要求 5 秒内再次调用 startForeground，
                // 而停止分支不走前台流程，反而可能触发 ForegroundServiceDidNotStartInTimeException
                startService(intent)
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "发送停止指令失败，回退为直接停止", e)
                stopService(Intent(this, CameraService::class.java))
            }
        }
        updateUI(false)
    }

    private fun isServiceRunning(): Boolean = CameraService.isRunning

    // ---------- UI 更新 ----------
    private fun updateUI(running: Boolean) {
        if (running) {
            tvStatus.text = "服务运行中"
            tvStatus.setTextColor(getColor(R.color.status_running))
        } else {
            tvStatus.text = "服务已停止"
            tvStatus.setTextColor(getColor(R.color.status_stopped))
            tvFps.text = "帧率: -- fps"
            tvCameraFacing.text = "摄像头: --"
            tvResolution.text = "分辨率: --"
        }

        // 按钮状态控制：运行时启动按钮置灰，停止按钮可用；停止时相反
        btnStart.isEnabled = !running
        btnStop.isEnabled = running

        // 查看画面按钮：仅服务运行且 MJPEG 推流开启时显示（预览依赖编码循环产帧）
        btnPreview.visibility =
            if (running && (SettingsRepository.get(this, "mjpeg_enabled") as? Boolean ?: true)) View.VISIBLE else View.GONE

        // 设置按钮背景色和文字颜色
        updateButtonAppearance(running)

        updateStorageInfo()
    }

    private fun updateButtonAppearance(running: Boolean) {
        val onPrimary = ColorStateList.valueOf(getColor(R.color.white))
        // 用 backgroundTint 而非 setBackgroundColor，保留 Material3 圆角与波纹
        if (running) {
            btnStart.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_disabled))
            btnStop.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_stopped))
        } else {
            btnStart.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_running))
            btnStop.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_disabled))
        }
        btnStart.setTextColor(onPrimary)
        btnStop.setTextColor(onPrimary)
    }

    override fun onResume() {
        super.onResume()
        updateStorageInfo()
    }

    // 存储统计复用单线程池，避免每次新建裸线程；代次号防止回调乱序覆盖
    private val storageExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "storage-info").apply { isDaemon = true }
    }
    private var storageGeneration = 0

    private fun updateStorageInfo() {
        val gen = ++storageGeneration
        // 从 MediaStore 统计录像总大小（放到后台线程，避免卡 UI）
        storageExecutor.execute {
            val totalSize = try {
                com.hpu.selfcammonitor.utils.StorageUtil.queryVideos(this).sumOf { it.size }
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "统计录像大小失败", e)
                0L
            }
            // 自愈检查：可用空间恢复到阈值以上时解除"已满"标记（用户删除录像/清理空间后）
            val freeBytes = getExternalFilesDir(null)?.let {
                try { StatFs(it.absolutePath).availableBytes } catch (_: Exception) { Long.MAX_VALUE }
            } ?: Long.MAX_VALUE
            if (freeBytes > storageFullThresholdBytes) storageFull = false
            runOnUiThread {
                if (isDestroyed || gen != storageGeneration) return@runOnUiThread
                if (storageFull) {
                    // 数字+计量单位+（已满）红色，"录像存储: "标签保持原色
                    val sizeStr = FileSizeFormatter.format(totalSize)
                    val text = "录像存储: $sizeStr（已满）"
                    val span = SpannableString(text)
                    span.setSpan(
                        ForegroundColorSpan(getColor(R.color.status_stopped)),
                        "录像存储: ".length, text.length,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    tvStorage.text = span
                } else {
                    tvStorage.text = "录像存储: ${FileSizeFormatter.format(totalSize)}"
                }
            }
        }
    }

}