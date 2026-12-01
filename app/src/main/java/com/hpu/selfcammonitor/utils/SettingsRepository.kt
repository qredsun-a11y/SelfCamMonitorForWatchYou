package com.hpu.selfcammonitor.utils

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import java.security.MessageDigest

/**
 * 配置仓库：App 设置页与 Web 配置页共用的唯一读写与校验入口。
 *
 * 设计目标：
 * - 字段元数据表（Field）统一描述 key/类型/范围/分组，两端共用，杜绝校验逻辑漂移；
 * - snapshot() 一次性读全量配置；apply() 按 patch 校验后写盘并广播热重载；
 * - Web 管理员密码独立存储（web_admin_hash），与预览认证 http_user/http_pass 分离。
 */
object SettingsRepository {

    private const val PREFS_NAME = "camera_prefs"
    private const val TAG = "SettingsRepository"
    const val RELOAD_ACTION = "com.hpu.selfcammonitor.RELOAD_CONFIG"

    // ===== Web 管理员密码 =====
    private const val WEB_HASH_KEY = "web_admin_hash"
    private const val WEB_SALT = "selfcam-web-admin-v1"
    const val DEFAULT_WEB_PASSWORD = "admin123"

    enum class FieldType { BOOL, INT, FLOAT, STRING, CHOICE }
    enum class Group { NORMAL, ADVANCED }

    data class Field(
        val key: String,
        val label: String,
        val type: FieldType,
        val group: Group,
        val def: Any,
        val min: Float? = null,
        val max: Float? = null,
        val choices: List<String> = emptyList(),   // CHOICE 型的合法值（字符串形式）
        val choiceLabels: Map<String, String> = emptyMap(),  // CHOICE 显示文案：value -> 标签；缺省时显示原值
        val sensitive: Boolean = false             // 敏感项：snapshot 不回明文，仅标记是否设置
    )

    /** 字段元数据表：驱动 Web 表单生成与两端校验。顺序即页面展示顺序。 */
    val FIELDS: List<Field> = listOf(
        // ---- 普通参数 ----
        Field("record_mode", "录像模式", FieldType.CHOICE, Group.NORMAL, 2,
            choices = listOf("0", "1", "2"),
            choiceLabels = mapOf("0" to "连续录像", "1" to "运动检测", "2" to "仅预览")),
        Field("fps", "帧率", FieldType.INT, Group.NORMAL, 10, min = 1f, max = 30f),
        Field("sensitivity", "运动灵敏度", FieldType.INT, Group.NORMAL, 15, min = 0f, max = 50f),
        Field("motion_clip_sec", "运动录像时长(秒)", FieldType.INT, Group.NORMAL, 30,
            choices = listOf("10", "30", "60", "180", "300")),
        Field("continuous_segment_sec", "连续分段时长(秒)", FieldType.INT, Group.NORMAL, 60,
            choices = listOf("60", "300", "600", "1800", "3600")),
        Field("mjpeg_enabled", "MJPEG 推流", FieldType.BOOL, Group.NORMAL, true),
        Field("yolo_enabled", "目标检测", FieldType.BOOL, Group.NORMAL, true),
        Field("yolo_confidence_threshold", "检测置信度", FieldType.FLOAT, Group.NORMAL, 0.2f, min = 0f, max = 0.7f),
        Field("yolo_target_classes", "目标类别", FieldType.STRING, Group.NORMAL, "person"),
        Field("dark_boost", "暗光增强", FieldType.BOOL, Group.NORMAL, true),
        Field("retention_days", "录像保存时长(天)", FieldType.CHOICE, Group.NORMAL, 30,
            choices = listOf("7", "30", "90")),

        // ---- 高级参数 ----
        Field("lan_sync_enabled", "SMB 备份开关", FieldType.BOOL, Group.ADVANCED, false),
        Field("smb_host", "SMB 地址", FieldType.STRING, Group.ADVANCED, ""),
        Field("smb_port", "SMB 端口", FieldType.INT, Group.ADVANCED, 445, min = 1f, max = 65535f),
        Field("smb_share", "SMB 共享目录", FieldType.STRING, Group.ADVANCED, ""),
        Field("smb_path", "SMB 子路径", FieldType.STRING, Group.ADVANCED, "WatchYou/videos"),
        Field("smb_user", "SMB 用户名", FieldType.STRING, Group.ADVANCED, ""),
        Field("smb_pass", "SMB 密码", FieldType.STRING, Group.ADVANCED, "", sensitive = true),
        Field("smb_domain", "SMB 域", FieldType.STRING, Group.ADVANCED, ""),
        Field("http_user", "预览用户名", FieldType.STRING, Group.ADVANCED, ""),
        Field("http_pass", "预览密码", FieldType.STRING, Group.ADVANCED, "", sensitive = true),
        Field("motion_alert_enabled", "运动报警", FieldType.BOOL, Group.ADVANCED, false),
        Field("alert_url", "报警 URL", FieldType.STRING, Group.ADVANCED, ""),
        Field("alert_quiet", "报警静默(分钟)", FieldType.INT, Group.ADVANCED, 30, min = 0f, max = 1440f),
        Field("monitor_start", "监控开始时间", FieldType.STRING, Group.ADVANCED, ""),
        Field("monitor_end", "监控结束时间", FieldType.STRING, Group.ADVANCED, ""),
        Field("boot_start", "开机自启", FieldType.BOOL, Group.ADVANCED, false),
        Field("camera_facing", "镜头朝向", FieldType.CHOICE, Group.ADVANCED, 0, choices = listOf("0", "1")),
        Field("resolution", "分辨率", FieldType.STRING, Group.ADVANCED, "640x480"),
        Field("yolo_iou_threshold", "IoU 阈值", FieldType.FLOAT, Group.ADVANCED, 0.45f, min = 0f, max = 1f)
    )

    private val byKey: Map<String, Field> = FIELDS.associateBy { it.key }

    data class ApplyResult(
        val ok: Boolean,
        val changed: List<String> = emptyList(),
        val errors: Map<String, String> = emptyMap()
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ===== 读取 =====

    /** 读单个字段（原始类型） */
    fun get(context: Context, key: String): Any? {
        val p = prefs(context)
        return when (key) {
            "record_mode" -> p.getInt(key, 2)
            "fps" -> p.getInt(key, 10)
            "sensitivity" -> p.getInt(key, 15)
            "motion_clip_sec" -> p.getInt(key, 30)
            "continuous_segment_sec" -> p.getInt(key, 60)
            "retention_days" -> p.getInt(key, 30)
            "smb_port" -> p.getInt(key, 445)
            "alert_quiet" -> p.getInt(key, 30)
            "camera_facing" -> p.getInt(key, 0)
            "yolo_confidence_threshold" -> p.getFloat(key, 0.2f)
            "yolo_iou_threshold" -> p.getFloat(key, 0.45f)
            "mjpeg_enabled", "yolo_enabled", "dark_boost", "lan_sync_enabled",
            "motion_alert_enabled", "boot_start" -> {
                val def = byKey[key]?.def as? Boolean ?: false
                p.getBoolean(key, def)
            }
            else -> p.getString(key, byKey[key]?.def as? String ?: "")
        }
    }

    /**
     * Web 用全量快照：敏感项不回明文，改为布尔标记（字段名 + "_set"）。
     */
    fun snapshot(context: Context): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        FIELDS.forEach { f ->
            if (f.sensitive) {
                val v = prefs(context).getString(f.key, "") ?: ""
                result["${f.key}_set"] = v.isNotBlank()
            } else {
                result[f.key] = get(context, f.key) ?: f.def
            }
        }
        result["web_password_initial"] = !hasWebPassword(context)
        return result
    }

    /** App 设置页用快照：含敏感项明文（本地应急入口需要可编辑回填） */
    fun snapshotForApp(context: Context): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        FIELDS.forEach { f -> result[f.key] = get(context, f.key) ?: f.def }
        return result
    }

    // ===== 写入 =====

    /**
     * 按 patch 校验并写入。patch 的 value 由调用方转成目标类型：
     * BOOL→Boolean、INT→Int、FLOAT→Float、CHOICE→Int或String、STRING→String。
     * Web 层负责把表单字符串转成对应类型后再调用。
     */
    fun apply(context: Context, patch: Map<String, Any>): ApplyResult {
        val errors = mutableMapOf<String, String>()
        val normalized = mutableMapOf<String, Any>()

        patch.forEach { (key, raw) ->
            val f = byKey[key]
            if (f == null) {
                errors[key] = "未知字段"
                return@forEach
            }
            val value = when (f.type) {
                FieldType.BOOL -> raw as? Boolean ?: (raw.toString().equals("true", true) || raw == "1")
                FieldType.INT -> (raw as? Number)?.toInt() ?: raw.toString().toIntOrNull()
                FieldType.FLOAT -> (raw as? Number)?.toFloat() ?: raw.toString().toFloatOrNull()
                FieldType.STRING, FieldType.CHOICE -> raw.toString()
            }
            if (value == null) {
                errors[key] = "数值格式非法"
                return@forEach
            }

            when (f.type) {
                FieldType.INT, FieldType.FLOAT -> {
                    val num = (value as Number).toFloat()
                    f.min?.let { if (num < it) errors[key] = "不能小于 $it" }
                    f.max?.let { if (num > it) errors[key] = "不能大于 $it" }
                }
                FieldType.CHOICE -> {
                    if (value.toString() !in f.choices) errors[key] = "无效选项"
                }
                else -> {}
            }
            normalized[key] = value
        }

        // 跨字段约束：目标类别至少一个有效项
        (normalized["yolo_target_classes"] as? String)?.let { spec ->
            val (ids, _) = ObjectDetector.parseTargetClassSpec(spec)
            if (ids.isEmpty()) errors["yolo_target_classes"] = "至少保留一个目标类别"
        }

        // 跨字段约束：报警 URL 为空时强制关闭报警开关
        val finalAlertUrl = (normalized["alert_url"] as? String)
            ?: prefs(context).getString("alert_url", "") ?: ""
        if (finalAlertUrl.isBlank() &&
            (normalized["motion_alert_enabled"] as? Boolean ?: get(context, "motion_alert_enabled") as Boolean)
        ) {
            normalized["motion_alert_enabled"] = false
        }

        if (errors.isNotEmpty()) return ApplyResult(false, errors = errors)

        val editor = prefs(context).edit()
        normalized.forEach { (key, value) ->
            when (byKey[key]!!.type) {
                FieldType.BOOL -> editor.putBoolean(key, value as Boolean)
                FieldType.INT -> editor.putInt(key, (value as Number).toInt())
                FieldType.FLOAT -> editor.putFloat(key, (value as Number).toFloat())
                FieldType.STRING -> editor.putString(key, value.toString())
                FieldType.CHOICE -> {
                    // CHOICE 的 prefs 存储类型按字段区分
                    when (key) {
                        "record_mode", "motion_clip_sec", "continuous_segment_sec",
                        "retention_days", "camera_facing" -> editor.putInt(key, value.toString().toInt())
                        else -> editor.putString(key, value.toString())
                    }
                }
            }
        }
        editor.apply()
        sendReload(context)
        return ApplyResult(true, changed = normalized.keys.toList())
    }

    fun sendReload(context: Context) {
        val intent = Intent(RELOAD_ACTION).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    /** App 设置页单字段即时写入的便捷封装 */
    fun patch(context: Context, key: String, value: Any): ApplyResult =
        apply(context, mapOf(key to value))

    // ===== Web 管理员密码 =====

    fun hasWebPassword(context: Context): Boolean =
        !prefs(context).getString(WEB_HASH_KEY, null).isNullOrBlank()

    fun verifyWebPassword(context: Context, password: String): Boolean {
        val stored = prefs(context).getString(WEB_HASH_KEY, null) ?: return password == DEFAULT_WEB_PASSWORD
        return hash(password) == stored
    }

    fun setWebPassword(context: Context, password: String) {
        prefs(context).edit().putString(WEB_HASH_KEY, hash(password)).apply()
    }

    /** 应急重置：清除 Web 密码哈希，下次访问回到首启改密流程 */
    fun resetWebPassword(context: Context) {
        prefs(context).edit().remove(WEB_HASH_KEY).apply()
    }

    private fun hash(password: String): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest((WEB_SALT + password).toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
