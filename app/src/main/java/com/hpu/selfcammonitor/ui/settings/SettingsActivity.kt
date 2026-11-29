package com.hpu.selfcammonitor.ui.settings

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.switchmaterial.SwitchMaterial
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.service.CameraService
import com.hpu.selfcammonitor.ui.widget.MultiSelectDropdown
import com.hpu.selfcammonitor.utils.ObjectDetector
import com.hpu.selfcammonitor.utils.SmbUploader
import com.hpu.selfcammonitor.utils.ToastUtil

class SettingsActivity : AppCompatActivity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var spResolution: AutoCompleteTextView
    private lateinit var spCameraFacing: AutoCompleteTextView
    private lateinit var seekBarFps: SeekBar
    private lateinit var tvFpsValue: TextView
    private lateinit var seekBarSensitivity: SeekBar
    private lateinit var tvSensitivityValue: TextView
    private lateinit var switchBoot: SwitchMaterial
    private lateinit var switchMotionAlert: SwitchMaterial
    private lateinit var etAlertUrl: EditText
    private lateinit var etAlertQuiet: EditText
    private lateinit var etStartTime: EditText
    private lateinit var etEndTime: EditText
    private lateinit var etUsername: EditText
    private lateinit var etPassword: EditText

    // 局域网 SMB 备份
    private lateinit var switchLanSync: SwitchMaterial
    private lateinit var etSmbHost: EditText
    private lateinit var etSmbPort: EditText
    private lateinit var etSmbShare: EditText
    private lateinit var etSmbPath: EditText
    private lateinit var etSmbUser: EditText
    private lateinit var etSmbPass: EditText
    private lateinit var etSmbDomain: EditText

    private lateinit var spinnerMotionDuration: AutoCompleteTextView
    private lateinit var spinnerContinuousDuration: AutoCompleteTextView

    // YOLO 设置
    private lateinit var switchYoloEnable: SwitchMaterial
    private lateinit var switchDarkBoost: SwitchMaterial
    private lateinit var seekBarYoloConfidence: SeekBar
    private lateinit var tvYoloConfidenceValue: TextView
    private lateinit var seekBarYoloIou: SeekBar
    private lateinit var tvYoloIouValue: TextView
    private lateinit var dropdownTargetClasses: MultiSelectDropdown

    // 当前展示的对话框，onDestroy 时统一 dismiss，避免窗口泄漏
    private var activeDialog: AlertDialog? = null

    // 回拨开关时抑制监听，避免重复保存与广播
    private var suppressMotionAlertListener = false

    private fun showManagedDialog(builder: AlertDialog.Builder): AlertDialog {
        activeDialog?.dismiss()
        return builder.create().also { activeDialog = it; it.show() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        prefs = getSharedPreferences("camera_prefs", MODE_PRIVATE)

        spCameraFacing = findViewById(R.id.spinnerCameraFacing)
        val facingLabels = resources.getStringArray(R.array.camera_facing_labels)
        spCameraFacing.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, facingLabels)
        )
        spCameraFacing.setText(facingLabels[prefs.getInt("camera_facing", 0)], false)

        spResolution = findViewById(R.id.spinnerResolution)
        // 动态加载支持的分辨率（按所选镜头朝向枚举）
        loadSupportedResolutions(prefs.getInt("camera_facing", 0))
        seekBarFps = findViewById(R.id.seekBarFps)
        tvFpsValue = findViewById(R.id.tvFpsValue)
        seekBarSensitivity = findViewById(R.id.seekBarSensitivity)
        tvSensitivityValue = findViewById(R.id.tvSensitivityValue)
        switchBoot = findViewById(R.id.switchBootStart)
        switchMotionAlert = findViewById(R.id.switchMotionAlert)
        etAlertUrl = findViewById(R.id.etAlertUrl)
        etAlertQuiet = findViewById(R.id.etAlertQuiet)
        etStartTime = findViewById(R.id.etStartTime)
        etEndTime = findViewById(R.id.etEndTime)
        etUsername = findViewById(R.id.etUsername)
        etPassword = findViewById(R.id.etPassword)
        switchLanSync = findViewById(R.id.switchLanSync)
        etSmbHost = findViewById(R.id.etSmbHost)
        etSmbPort = findViewById(R.id.etSmbPort)
        etSmbShare = findViewById(R.id.etSmbShare)
        etSmbPath = findViewById(R.id.etSmbPath)
        etSmbUser = findViewById(R.id.etSmbUser)
        etSmbPass = findViewById(R.id.etSmbPass)
        etSmbDomain = findViewById(R.id.etSmbDomain)
        spinnerMotionDuration = findViewById(R.id.spinner_motion_duration)
        spinnerMotionDuration.setAdapter(
            ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item,
                resources.getStringArray(R.array.motion_duration_labels)
            )
        )
        spinnerContinuousDuration = findViewById(R.id.spinner_continuous_duration)
        spinnerContinuousDuration.setAdapter(
            ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item,
                resources.getStringArray(R.array.continuous_duration_labels)
            )
        )

        // YOLO 设置
        switchYoloEnable = findViewById(R.id.switchYoloEnable)
        switchDarkBoost = findViewById(R.id.switchDarkBoost)
        seekBarYoloConfidence = findViewById(R.id.seekBarYoloConfidence)
        tvYoloConfidenceValue = findViewById(R.id.tvYoloConfidenceValue)
        seekBarYoloIou = findViewById(R.id.seekBarYoloIou)
        tvYoloIouValue = findViewById(R.id.tvYoloIouValue)
        dropdownTargetClasses = findViewById(R.id.dropdownTargetClasses)

        loadSettings()
        setupListeners()

        findViewById<Button>(R.id.btnSave).setOnClickListener { saveSettings() }

        findViewById<Button>(R.id.btnCancel).setOnClickListener {
            finish()   // 返回上一页（主界面）
        }

        findViewById<ImageView>(R.id.btnHelpSensitivity).setOnClickListener {
            showManagedDialog(
                AlertDialog.Builder(this)
                    .setTitle("检测灵敏度说明")
                    .setMessage("动作识别灵敏度数值越低越敏感。\n\n数值越小，越轻微的画面变化就会触发运动检测；数值越大，需要更明显的画面变化才会触发。")
                    .setPositiveButton("知道了", null)
            )
        }

        findViewById<Button>(R.id.btnSmbTest).setOnClickListener { testSmbConnection() }
    }

    /**
     * 测试 SMB 连接：先用当前输入框内容落盘，再走与上传相同的连接代码。
     * 测试成功不等于一定能写入（可能没权限），但能提前发现地址/端口/账号错误。
     */
    private fun testSmbConnection() {
        persistSmbSettings()
        if (SmbUploader.readConfig(this).host.isBlank() ||
            SmbUploader.readConfig(this).share.isBlank()) {
            ToastUtil.show(this, "请先填写服务器地址和共享目录")
            return
        }
        ToastUtil.show(this, "正在测试 SMB 连接…")
        SmbUploader.testConnection(this) { ok, message ->
            ToastUtil.show(this, if (ok) "连接成功：$message" else "连接失败：$message")
        }
    }

    /** 把 SMB 输入框内容写入 SharedPreferences，供测试连接及录像服务读取。 */
    private fun persistSmbSettings() {
        prefs.edit()
            .putBoolean("lan_sync_enabled", switchLanSync.isChecked)
            .putString("smb_host", etSmbHost.text.toString().trim())
            .putInt("smb_port", etSmbPort.text.toString().trim().toIntOrNull() ?: 445)
            .putString("smb_share", etSmbShare.text.toString().trim())
            .putString("smb_path", etSmbPath.text.toString().trim().ifBlank { "WatchYou/videos" })
            .putString("smb_user", etSmbUser.text.toString().trim())
            .putString("smb_pass", etSmbPass.text.toString())
            .putString("smb_domain", etSmbDomain.text.toString().trim())
            .apply()
    }

    /**
     * 点击输入框以外的区域时：清除焦点并隐藏软键盘。
     * 下拉框的选项弹层属于独立窗口，点选选项不会经过此处，不受影响。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_UP) {
            val focused = currentFocus
            if (focused is EditText) {
                val rect = Rect()
                focused.getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    focused.clearFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(focused.windowToken, 0)
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun loadSettings() {
        var fps = prefs.getInt("fps", 10)
        if (fps > 30) fps = 30
        seekBarFps.progress = fps
        tvFpsValue.text = "${seekBarFps.progress} fps"

        seekBarSensitivity.progress = prefs.getInt("sensitivity", 15).coerceIn(0, 50)
        tvSensitivityValue.text = seekBarSensitivity.progress.toString()

        switchBoot.isChecked = prefs.getBoolean("boot_start", false)
        // URL 为空时强制回退为关：防止历史上被打开、但 URL 后来被清空的配置残留
        if (prefs.getBoolean("motion_alert_enabled", false) &&
            prefs.getString("alert_url", "")?.isNotBlank() == true) {
            switchMotionAlert.isChecked = true
        }
        etAlertUrl.setText(prefs.getString("alert_url", ""))
        etAlertQuiet.setText(prefs.getInt("alert_quiet", 30).toString())
        etStartTime.setText(prefs.getString("monitor_start", ""))
        etEndTime.setText(prefs.getString("monitor_end", ""))
        etUsername.setText(prefs.getString("http_user", ""))
        etPassword.setText(prefs.getString("http_pass", ""))

        // 局域网 SMB 备份
        switchLanSync.isChecked = prefs.getBoolean("lan_sync_enabled", false)
        etSmbHost.setText(prefs.getString("smb_host", ""))
        etSmbPort.setText(prefs.getInt("smb_port", 445).toString())
        etSmbShare.setText(prefs.getString("smb_share", ""))
        etSmbPath.setText(prefs.getString("smb_path", "WatchYou/videos"))
        etSmbUser.setText(prefs.getString("smb_user", ""))
        etSmbPass.setText(prefs.getString("smb_pass", ""))
        etSmbDomain.setText(prefs.getString("smb_domain", ""))

        // 加载运动录像时长（秒）
        val motionSec = prefs.getInt("motion_clip_sec", CameraService.Companion.DEFAULT_MOTION_CLIP_SEC)
        val motionValues = resources.getStringArray(R.array.motion_duration_values)
        val motionLabels = resources.getStringArray(R.array.motion_duration_labels)
        val motionIndex = motionValues.indexOf(motionSec.toString())
        if (motionIndex >= 0) spinnerMotionDuration.setText(motionLabels[motionIndex], false)

        // 加载连续录像分段时长（秒）
        val continuousSec = prefs.getInt("continuous_segment_sec", CameraService.Companion.DEFAULT_CONTINUOUS_SEGMENT_SEC)
        val continuousValues = resources.getStringArray(R.array.continuous_duration_values)
        val continuousLabels = resources.getStringArray(R.array.continuous_duration_labels)
        val continuousIndex = continuousValues.indexOf(continuousSec.toString())
        if (continuousIndex >= 0) spinnerContinuousDuration.setText(continuousLabels[continuousIndex], false)

        // YOLO 设置
        switchYoloEnable.isChecked = prefs.getBoolean("yolo_enabled", true)
        switchDarkBoost.isChecked = prefs.getBoolean("dark_boost", true)
        val confidence = prefs.getFloat("yolo_confidence_threshold", 0.2f).coerceIn(0f, 0.7f)
        seekBarYoloConfidence.progress = (confidence * 100).toInt()
        tvYoloConfidenceValue.text = String.format("%.2f", confidence)
        val iou = prefs.getFloat("yolo_iou_threshold", 0.45f)
        seekBarYoloIou.progress = (iou * 100).toInt()
        tvYoloIouValue.text = String.format("%.2f", iou)
        // 检测目标类别：多选下拉回填。配置串兼容旧的「名称」与「ID」两种写法，
        // 解析规则与 CameraService 共用 ObjectDetector.parseTargetClassSpec，避免两处漂移。
        val targetSpec = prefs.getString("yolo_target_classes", "person") ?: "person"
        val (targetIds, invalidIds) = ObjectDetector.parseTargetClassSpec(targetSpec)
        if (invalidIds.isNotEmpty()) {
            Log.w("Settings", "目标类别配置中存在无法识别的项，已忽略: $invalidIds")
        }
        dropdownTargetClasses.setSelected(targetIds)
    }

    private fun loadSupportedResolutions(cameraFacing: Int) {
        val cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        val resolutionItems = mutableListOf<String>()

        try {
            val targetFacing = if (cameraFacing == 1) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val characteristics = cameraManager.getCameraCharacteristics(id)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                facing == targetFacing
            } ?: cameraManager.cameraIdList[0]

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val configMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val outputSizes = configMap?.getOutputSizes(ImageFormat.YUV_420_888)

            outputSizes?.forEach { size ->
                val aspect = size.width.toFloat() / size.height.toFloat()
                // 只保留主流横屏比例，且宽度在 320~1920 之间
                if (size.width in 320..1920 && size.height >= 240 &&
                    aspect >= 1.33f && aspect <= 1.78f) {
                    val label = "${size.width}x${size.height}"
                    if (label !in resolutionItems) {
                        resolutionItems.add(label)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("Settings", "获取摄像头分辨率失败", e)
        }

        // 兜底安全列表
        if (resolutionItems.isEmpty()) {
            resolutionItems.addAll(listOf("320x240", "640x480", "1280x720", "1920x1080"))
        }

        spResolution.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, resolutionItems)
        )

        val savedRes = prefs.getString("resolution", "640x480") ?: "640x480"
        val index = resolutionItems.indexOf(savedRes).coerceAtLeast(0)
        spResolution.setText(resolutionItems[index], false)
    }

    private fun setupListeners() {
        // 切换镜头时立即按新朝向重新枚举分辨率列表
        spCameraFacing.setOnItemClickListener { _, _, position, _ ->
            loadSupportedResolutions(position)
        }

        seekBarFps.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                tvFpsValue.text = "$progress fps"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        seekBarSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                tvSensitivityValue.text = progress.toString()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })

        spinnerMotionDuration.setOnItemClickListener { _, _, position, _ ->
            val values = resources.getStringArray(R.array.motion_duration_values)
            val seconds = values[position].toInt()
            prefs.edit().putInt("motion_clip_sec", seconds).apply()
            sendReloadBroadcast()   // 实时通知服务生效
        }

        spinnerContinuousDuration.setOnItemClickListener { _, _, position, _ ->
            val values = resources.getStringArray(R.array.continuous_duration_values)
            val seconds = values[position].toInt()
            prefs.edit().putInt("continuous_segment_sec", seconds).apply()
            sendReloadBroadcast()
        }

        // YOLO 设置监听器
        switchYoloEnable.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("yolo_enabled", isChecked).apply()
            sendReloadBroadcast()
        }

        switchDarkBoost.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("dark_boost", isChecked).apply()
            sendReloadBroadcast()
        }

        seekBarYoloConfidence.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val value = progress / 100f
                tvYoloConfidenceValue.text = String.format("%.2f", value)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val value = seekBar.progress / 100f
                prefs.edit().putFloat("yolo_confidence_threshold", value).apply()
                sendReloadBroadcast()
            }
        })

        seekBarYoloIou.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val value = progress / 100f
                tvYoloIouValue.text = String.format("%.2f", value)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val value = seekBar.progress / 100f
                prefs.edit().putFloat("yolo_iou_threshold", value).apply()
                sendReloadBroadcast()
            }
        })

        // 检测目标类别：勾选后即时保存并热生效，
        // 与本页的分辨率/录像时长等下拉框行为保持一致（改完无需再点「保存设置」）
        dropdownTargetClasses.onSelectionChanged = { ids ->
            val spec = ObjectDetector.TARGET_CLASS_OPTIONS
                .filter { ids.contains(it.first) }
                .joinToString(",") { it.second }
            prefs.edit().putString("yolo_target_classes", spec).apply()
            sendReloadBroadcast()
        }

        // 监控时间段：点击弹出时间选择器，不允许手动输入
        etStartTime.setOnClickListener { showTimePicker(etStartTime, "选择监控开始时间") }
        etEndTime.setOnClickListener { showTimePicker(etEndTime, "选择监控结束时间") }

        // 运动报警开关：即时保存并热生效；URL 未配置时禁止打开
        switchMotionAlert.setOnCheckedChangeListener { _, isChecked ->
            if (suppressMotionAlertListener) return@setOnCheckedChangeListener
            if (isChecked && etAlertUrl.text.toString().trim().isBlank()) {
                suppressMotionAlertListener = true
                switchMotionAlert.isChecked = false  // 不触发本监听，避免多保存一次并发广播
                suppressMotionAlertListener = false
                ToastUtil.show(this, "请先在下方配置报警接收 URL")
                return@setOnCheckedChangeListener
            }
            prefs.edit().putBoolean("motion_alert_enabled", isChecked).apply()
            sendReloadBroadcast()
        }

        // SMB 开关即时生效；地址等文本项随「保存设置」落盘
        switchLanSync.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("lan_sync_enabled", isChecked).apply()
            if (isChecked && (etSmbHost.text.toString().isBlank() || etSmbShare.text.toString().isBlank())) {
                ToastUtil.show(this, "请填写服务器地址和共享目录")
            }
            sendReloadBroadcast()
        }
    }

    /**
     * 弹出紧凑的滚轮时间选择器（小时 + 分钟），选中后以 HH:mm 格式回填目标输入框。
     * 相比系统时钟样式弹框更小巧，圆角与按钮颜色跟随应用 Material3 主题。
     */
    private fun showTimePicker(target: EditText, title: String) {
        val parts = target.text.toString().split(":")
        val initHour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 0
        val initMinute = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0

        val density = resources.displayMetrics.density
        val hourPicker = NumberPicker(this).apply {
            minValue = 0
            maxValue = 23
            value = initHour
            wrapSelectorWheel = true
            setFormatter { "%02d".format(it) }
        }
        val minutePicker = NumberPicker(this).apply {
            minValue = 0
            maxValue = 59
            value = initMinute
            wrapSelectorWheel = true
            setFormatter { "%02d".format(it) }
        }
        val colon = TextView(this).apply {
            text = ":"
            textSize = 22f
            setTextColor(getColor(R.color.text_primary))
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER_VERTICAL }
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val vp = (12 * density).toInt()
            setPadding(0, vp, 0, vp)
            addView(hourPicker)
            addView(colon)
            addView(minutePicker)
        }

        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(container)
                .setPositiveButton("确定") { _, _ ->
                    target.setText("%02d:%02d".format(hourPicker.value, minutePicker.value))
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun sendReloadBroadcast() {
        val intent = Intent("com.hpu.selfcammonitor.RELOAD_CONFIG")
        intent.setPackage(packageName)  // 显式广播：防系统过滤隐式广播
        sendBroadcast(intent)
    }

    private fun saveSettings() {
        // 下拉框取值：读取显示文本并反查对应索引
        val resolution = spResolution.text.toString()
        val facingLabels = resources.getStringArray(R.array.camera_facing_labels)
        val cameraFacing = facingLabels.indexOf(spCameraFacing.text.toString()).coerceAtLeast(0)
        val motionLabels = resources.getStringArray(R.array.motion_duration_labels)
        val motionValues = resources.getStringArray(R.array.motion_duration_values)
        val motionSec = motionValues[motionLabels.indexOf(spinnerMotionDuration.text.toString()).coerceAtLeast(0)].toInt()
        val continuousLabels = resources.getStringArray(R.array.continuous_duration_labels)
        val continuousValues = resources.getStringArray(R.array.continuous_duration_values)
        val continuousSec = continuousValues[continuousLabels.indexOf(spinnerContinuousDuration.text.toString()).coerceAtLeast(0)].toInt()

        // 保存时 URL 若被清空，同步关闭运动报警开关（服务端空 URL 本就不发送，这里保持配置自洽）
        if (etAlertUrl.text.toString().trim().isBlank()) {
            prefs.edit().putBoolean("motion_alert_enabled", false).apply()
            switchMotionAlert.isChecked = false
        }

        // YOLO 设置
        val yoloConfidence = seekBarYoloConfidence.progress / 100f
        val yoloIou = seekBarYoloIou.progress / 100f
        val yoloTargetClasses = dropdownTargetClasses.getSelectionSpec()
            .takeIf { it.isNotBlank() } ?: "person"

        prefs.edit()
            .putString("resolution", resolution)   // 保存纯字符串
            .putInt("camera_facing", cameraFacing)  // 镜头：0=后置，1=前置
            .putInt("fps", seekBarFps.progress)
            .putInt("sensitivity", seekBarSensitivity.progress)
            .putBoolean("boot_start", switchBoot.isChecked)
            .putBoolean("motion_alert_enabled", switchMotionAlert.isChecked)
            .putString("alert_url", etAlertUrl.text.toString().trim())
            .putInt("alert_quiet", etAlertQuiet.text.toString().toIntOrNull() ?: 30)
            .putString("monitor_start", etStartTime.text.toString().trim())
            .putString("monitor_end", etEndTime.text.toString().trim())
            .putString("http_user", etUsername.text.toString().trim())
            .putString("http_pass", etPassword.text.toString().trim())
            .putInt("motion_clip_sec", motionSec)
            .putInt("continuous_segment_sec", continuousSec)
            // YOLO 设置
            .putBoolean("yolo_enabled", switchYoloEnable.isChecked)
            .putBoolean("dark_boost", switchDarkBoost.isChecked)
            .putFloat("yolo_confidence_threshold", yoloConfidence)
            .putFloat("yolo_iou_threshold", yoloIou)
            .putString("yolo_target_classes", yoloTargetClasses)
            .apply()

        persistSmbSettings()

        ToastUtil.show(this, "设置已保存")
        // 发送广播通知服务重新加载
        sendBroadcast(Intent("com.hpu.selfcammonitor.RELOAD_CONFIG").setPackage(packageName))
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        activeDialog?.dismiss()
        activeDialog = null
    }
}