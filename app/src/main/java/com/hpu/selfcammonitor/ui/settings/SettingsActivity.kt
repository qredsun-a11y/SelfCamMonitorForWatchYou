package com.hpu.selfcammonitor.ui.settings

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
import com.hpu.selfcammonitor.utils.SettingsRepository
import com.hpu.selfcammonitor.utils.SmbUploader
import com.hpu.selfcammonitor.utils.ToastUtil

class SettingsActivity : AppCompatActivity() {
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

        spCameraFacing = findViewById(R.id.spinnerCameraFacing)
        val facingLabels = resources.getStringArray(R.array.camera_facing_labels)
        spCameraFacing.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, facingLabels)
        )
        spCameraFacing.setText(facingLabels[SettingsRepository.get(this, "camera_facing") as Int], false)

        spResolution = findViewById(R.id.spinnerResolution)
        // 动态加载支持的分辨率（按所选镜头朝向枚举）
        loadSupportedResolutions(SettingsRepository.get(this, "camera_facing") as Int)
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
        findViewById<Button>(R.id.btnResetWebPassword).setOnClickListener { confirmResetWebPassword() }
    }

    /**
     * Web 改完配置后回到本页要看到最新值，避免用旧值覆盖新值。
     * 用 onResume 重载而非仅 onCreate——设置页可能前台停留期间被 Web 改动。
     */
    override fun onResume() {
        super.onResume()
        loadSettings()
    }

    /** 应急重置 Web 配置页密码：本地物理持有手机视为已授权，免输旧密码 */
    private fun confirmResetWebPassword() {
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("重置 Web 配置页密码")
                .setMessage("重置后，访问 /setting 会要求重新设置一个新密码（默认密码将临时恢复）。确定继续？")
                .setPositiveButton("确定重置") { _, _ ->
                    SettingsRepository.resetWebPassword(this)
                    ToastUtil.show(this, "已重置，Web 配置页将要求重新设置密码")
                }
                .setNegativeButton("取消", null)
        )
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

    /** 把 SMB 输入框内容写入 Repository，供测试连接及录像服务读取。 */
    private fun persistSmbSettings() {
        SettingsRepository.apply(
            this,
            mapOf(
                "lan_sync_enabled" to switchLanSync.isChecked,
                "smb_host" to etSmbHost.text.toString().trim(),
                "smb_port" to (etSmbPort.text.toString().trim().toIntOrNull() ?: 445),
                "smb_share" to etSmbShare.text.toString().trim(),
                "smb_path" to etSmbPath.text.toString().trim().ifBlank { "WatchYou/videos" },
                "smb_user" to etSmbUser.text.toString().trim(),
                "smb_pass" to etSmbPass.text.toString(),
                "smb_domain" to etSmbDomain.text.toString().trim()
            )
        )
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
        // 统一从 Repository 读（含敏感项明文），与 Web 共用同一读取入口。
        val s = SettingsRepository.snapshotForApp(this)
        fun bool(key: String) = s[key] as? Boolean ?: false
        fun int(key: String, def: Int = 0) = (s[key] as? Number)?.toInt() ?: def
        fun flt(key: String, def: Float = 0f) = (s[key] as? Number)?.toFloat() ?: def
        fun str(key: String, def: String = "") = s[key] as? String ?: def

        val fps = int("fps", 10).coerceAtMost(30)
        seekBarFps.progress = fps
        tvFpsValue.text = "${seekBarFps.progress} fps"

        seekBarSensitivity.progress = int("sensitivity", 15).coerceIn(0, 50)
        tvSensitivityValue.text = seekBarSensitivity.progress.toString()

        switchBoot.isChecked = bool("boot_start")
        // URL 为空时强制回退为关：防止历史上被打开、但 URL 后来被清空的配置残留
        switchMotionAlert.isChecked = bool("motion_alert_enabled") && str("alert_url").isNotBlank()
        etAlertUrl.setText(str("alert_url"))
        etAlertQuiet.setText(int("alert_quiet", 30).toString())
        etStartTime.setText(str("monitor_start"))
        etEndTime.setText(str("monitor_end"))
        etUsername.setText(str("http_user"))
        etPassword.setText(str("http_pass"))

        // 局域网 SMB 备份
        switchLanSync.isChecked = bool("lan_sync_enabled")
        etSmbHost.setText(str("smb_host"))
        etSmbPort.setText(int("smb_port", 445).toString())
        etSmbShare.setText(str("smb_share"))
        etSmbPath.setText(str("smb_path", "WatchYou/videos"))
        etSmbUser.setText(str("smb_user"))
        etSmbPass.setText(str("smb_pass"))
        etSmbDomain.setText(str("smb_domain"))

        // 加载运动录像时长（秒）
        val motionSec = int("motion_clip_sec", CameraService.Companion.DEFAULT_MOTION_CLIP_SEC)
        val motionValues = resources.getStringArray(R.array.motion_duration_values)
        val motionLabels = resources.getStringArray(R.array.motion_duration_labels)
        val motionIndex = motionValues.indexOf(motionSec.toString())
        if (motionIndex >= 0) spinnerMotionDuration.setText(motionLabels[motionIndex], false)

        // 加载连续录像分段时长（秒）
        val continuousSec = int("continuous_segment_sec", CameraService.Companion.DEFAULT_CONTINUOUS_SEGMENT_SEC)
        val continuousValues = resources.getStringArray(R.array.continuous_duration_values)
        val continuousLabels = resources.getStringArray(R.array.continuous_duration_labels)
        val continuousIndex = continuousValues.indexOf(continuousSec.toString())
        if (continuousIndex >= 0) spinnerContinuousDuration.setText(continuousLabels[continuousIndex], false)

        // YOLO 设置
        switchYoloEnable.isChecked = bool("yolo_enabled")
        switchDarkBoost.isChecked = bool("dark_boost")
        val confidence = flt("yolo_confidence_threshold", 0.2f).coerceIn(0f, 0.7f)
        seekBarYoloConfidence.progress = (confidence * 100).toInt()
        tvYoloConfidenceValue.text = String.format("%.2f", confidence)
        val iou = flt("yolo_iou_threshold", 0.45f)
        seekBarYoloIou.progress = (iou * 100).toInt()
        tvYoloIouValue.text = String.format("%.2f", iou)
        // 检测目标类别：多选下拉回填。配置串兼容旧的「名称」与「ID」两种写法，
        // 解析规则与 CameraService 共用 ObjectDetector.parseTargetClassSpec，避免两处漂移。
        val targetSpec = str("yolo_target_classes", "person")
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

        val savedRes = SettingsRepository.get(this, "resolution") as? String ?: "640x480"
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
            SettingsRepository.patch(this, "motion_clip_sec", seconds)
        }

        spinnerContinuousDuration.setOnItemClickListener { _, _, position, _ ->
            val values = resources.getStringArray(R.array.continuous_duration_values)
            val seconds = values[position].toInt()
            SettingsRepository.patch(this, "continuous_segment_sec", seconds)
        }

        // YOLO 设置监听器
        switchYoloEnable.setOnCheckedChangeListener { _, isChecked ->
            SettingsRepository.patch(this, "yolo_enabled", isChecked)
        }

        switchDarkBoost.setOnCheckedChangeListener { _, isChecked ->
            SettingsRepository.patch(this, "dark_boost", isChecked)
        }

        seekBarYoloConfidence.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val value = progress / 100f
                tvYoloConfidenceValue.text = String.format("%.2f", value)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val value = seekBar.progress / 100f
                SettingsRepository.patch(this@SettingsActivity, "yolo_confidence_threshold", value)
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
                SettingsRepository.patch(this@SettingsActivity, "yolo_iou_threshold", value)
            }
        })

        // 检测目标类别：勾选后即时保存并热生效，
        // 与本页的分辨率/录像时长等下拉框行为保持一致（改完无需再点「保存设置」）
        dropdownTargetClasses.onSelectionChanged = { ids ->
            val spec = ObjectDetector.TARGET_CLASS_OPTIONS
                .filter { ids.contains(it.first) }
                .joinToString(",") { it.second }
            SettingsRepository.patch(this, "yolo_target_classes", spec)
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
            SettingsRepository.patch(this, "motion_alert_enabled", isChecked)
        }

        // SMB 开关即时生效；地址等文本项随「保存设置」落盘
        switchLanSync.setOnCheckedChangeListener { _, isChecked ->
            SettingsRepository.patch(this, "lan_sync_enabled", isChecked)
            if (isChecked && (etSmbHost.text.toString().isBlank() || etSmbShare.text.toString().isBlank())) {
                ToastUtil.show(this, "请填写服务器地址和共享目录")
            }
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

        val yoloTargetClasses = dropdownTargetClasses.getSelectionSpec()
            .takeIf { it.isNotBlank() } ?: "person"

        // 统一走 Repository 校验 + 写入（跨字段约束如"URL 空关报警"在 Repository 内处理）
        val result = SettingsRepository.apply(
            this,
            mapOf(
                "resolution" to resolution,
                "camera_facing" to cameraFacing,
                "fps" to seekBarFps.progress,
                "sensitivity" to seekBarSensitivity.progress,
                "boot_start" to switchBoot.isChecked,
                "motion_alert_enabled" to switchMotionAlert.isChecked,
                "alert_url" to etAlertUrl.text.toString().trim(),
                "alert_quiet" to (etAlertQuiet.text.toString().toIntOrNull() ?: 30),
                "monitor_start" to etStartTime.text.toString().trim(),
                "monitor_end" to etEndTime.text.toString().trim(),
                "http_user" to etUsername.text.toString().trim(),
                "http_pass" to etPassword.text.toString().trim(),
                "motion_clip_sec" to motionSec,
                "continuous_segment_sec" to continuousSec,
                "yolo_enabled" to switchYoloEnable.isChecked,
                "dark_boost" to switchDarkBoost.isChecked,
                "yolo_confidence_threshold" to (seekBarYoloConfidence.progress / 100f),
                "yolo_iou_threshold" to (seekBarYoloIou.progress / 100f),
                "yolo_target_classes" to yoloTargetClasses
            )
        )

        persistSmbSettings()

        if (!result.ok) {
            val detail = result.errors.entries.joinToString("；") { "${it.key}: ${it.value}" }
            ToastUtil.show(this, "部分设置未保存：$detail", longDuration = true)
            return
        }
        ToastUtil.show(this, "设置已保存")
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        activeDialog?.dismiss()
        activeDialog = null
    }
}