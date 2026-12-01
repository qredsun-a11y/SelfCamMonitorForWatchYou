package com.hpu.selfcammonitor.service

import android.content.Context
import android.content.Intent
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONObject
import java.security.SecureRandom
import com.hpu.selfcammonitor.utils.SettingsRepository

/**
 * Web 配置接口：管理员密码认证 + 参数读写 + 服务控制 + 保留期清理。
 *
 * 认证与预览流(http_user/http_pass)完全分离：
 * - 配置页用 web_admin_hash（默认 admin123，首启强制改密）；
 * - 会话 token 存内存、Cookie 传递，重启失效。
 *
 * 路由在 StreamServer.serve() 中按前缀分流过来，不走预览的 Basic Auth。
 */
class ConfigApi(
    private val context: Context,
    private val control: Control
) {
    interface Control {
        val serviceRunning: Boolean
        fun startService()
        fun stopService()
        fun triggerRetentionClean(): String
    }

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val sessionTtlMs = 30 * 60 * 1000L
    private val random = SecureRandom()

    fun handle(session: IHTTPSession): Response {
        // 不调用 parseBody：实测 NanoHTTPD 2.3.1 对 application/json 不填充 parms，
        // 且会消费 inputStream。统一在 bodyJson() 中直接读原始流。
        val path = session.uri
        return when {
            path == "/setting" && session.method == Method.GET -> serveSetting(session)
            path == "/api/login" && session.method == Method.POST -> login(session)
            path == "/api/logout" && session.method == Method.POST -> logout(session)
            path == "/api/password" && session.method == Method.POST -> changePassword(session)
            path == "/api/config" && session.method == Method.GET -> getConfig(session)
            path == "/api/config" && session.method == Method.POST -> postConfig(session)
            path == "/api/service/start" && session.method == Method.POST -> service(session, true)
            path == "/api/service/stop" && session.method == Method.POST -> service(session, false)
            path == "/api/retention/clean" && session.method == Method.POST -> retentionClean(session)
            else -> NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404")
        }
    }

    // ===== 认证 =====

    private fun serveSetting(session: IHTTPSession): Response {
        // 首启（未设置过 Web 密码）：已登录则进改密页，否则进登录页
        if (!SettingsRepository.hasWebPassword(context)) {
            val token = tokenFromCookie(session)
            if (token != null && isValid(token)) {
                return html(ConfigPageHtml.changePasswordPage())
            }
            return html(ConfigPageHtml.loginPage())
        }
        val token = tokenFromCookie(session)
        if (token == null || !isValid(token)) {
            return html(ConfigPageHtml.loginPage())
        }
        return html(ConfigPageHtml.configPage())
    }

    private fun login(session: IHTTPSession): Response {
        val body = bodyJson(session)
        val password = body.optString("password", "")
        if (!SettingsRepository.verifyWebPassword(context, password)) {
            return json(401, JSONObject().put("ok", false).put("msg", "密码错误"))
        }
        val token = newToken()
        val res = json(200, JSONObject()
            .put("ok", true)
            .put("needChangePassword", !SettingsRepository.hasWebPassword(context)))
        res.addHeader("Set-Cookie", "sc_token=$token; Path=/; HttpOnly; SameSite=Strict")
        return res
    }

    private fun logout(session: IHTTPSession): Response {
        tokenFromCookie(session)?.let { sessions.remove(it) }
        val res = json(200, JSONObject().put("ok", true))
        res.addHeader("Set-Cookie", "sc_token=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
        return res
    }

    private fun changePassword(session: IHTTPSession): Response {
        // 改密本身只要求会话有效：首启时用户拿默认密码登录后，正是要靠这个接口完成强制改密。
        // 不能走 requireAuth（它要求已改密），否则首启无法改密。
        if (!requireToken(session)) return unauthorized()
        val body = bodyJson(session)
        val newPassword = body.optString("newPassword", "")
        if (newPassword.length < 6) {
            return json(400, JSONObject().put("ok", false).put("msg", "密码至少 6 位"))
        }
        SettingsRepository.setWebPassword(context, newPassword)
        return json(200, JSONObject().put("ok", true))
    }

    // ===== 配置读写 =====

    private fun getConfig(session: IHTTPSession): Response {
        if (!requireAuth(session)) return unauthorized()
        val snapshot = SettingsRepository.snapshot(context)
        val fields = org.json.JSONArray()
        SettingsRepository.FIELDS.forEach { f ->
            fields.put(JSONObject()
                .put("key", f.key)
                .put("label", f.label)
                .put("type", f.type.name)
                .put("group", f.group.name)
                .put("def", f.def)
                .put("min", f.min)
                .put("max", f.max)
                .put("choices", org.json.JSONArray(f.choices))
                .put("choiceLabels", org.json.JSONObject(f.choiceLabels))
                .put("sensitive", f.sensitive))
        }
        val values = JSONObject()
        snapshot.forEach { (k, v) -> values.put(k, v) }
        return json(200, JSONObject()
            .put("ok", true)
            .put("fields", fields)
            .put("values", values)
            .put("serviceRunning", control.serviceRunning))
    }

    private fun postConfig(session: IHTTPSession): Response {
        if (!requireAuth(session)) return unauthorized()
        val body = bodyJson(session)
        val patch = mutableMapOf<String, Any>()
        body.keys().forEach { key ->
            val v = body.get(key)
            patch[key] = when (v) {
                is JSONObject, is org.json.JSONArray -> v.toString()
                JSONObject.NULL -> ""
                else -> v
            }
        }
        val result = SettingsRepository.apply(context, patch)
        return if (result.ok) {
            json(200, JSONObject().put("ok", true).put("changed", org.json.JSONArray(result.changed)))
        } else {
            val errs = JSONObject()
            result.errors.forEach { (k, v) -> errs.put(k, v) }
            json(400, JSONObject().put("ok", false).put("errors", errs))
        }
    }

    // ===== 服务控制 =====

    private fun service(session: IHTTPSession, start: Boolean): Response {
        if (!requireAuth(session)) return unauthorized()
        if (start) {
            if (control.serviceRunning) {
                return json(200, JSONObject().put("ok", true).put("msg", "监控已在运行"))
            }
            control.startService()
        } else {
            if (!control.serviceRunning) {
                return json(200, JSONObject().put("ok", true).put("msg", "监控未运行"))
            }
            control.stopService()
        }
        return json(200, JSONObject().put("ok", true))
    }

    private fun retentionClean(session: IHTTPSession): Response {
        if (!requireAuth(session)) return unauthorized()
        val message = try {
            control.triggerRetentionClean()
        } catch (e: Exception) {
            return json(500, JSONObject().put("ok", false).put("msg", e.message ?: "清理失败"))
        }
        return json(200, JSONObject().put("ok", true).put("msg", message))
    }

    // ===== 工具 =====

    /**
     * 配置接口认证：会话有效 + 已完成首启改密。
     * 首启未改密时一律拒绝，强制用户先设置新密码（改密页 accessible），
     * 防止拿默认密码登录后绕过改密页直接改配置。
     */
    private fun requireAuth(session: IHTTPSession): Boolean {
        if (!requireToken(session)) return false
        return SettingsRepository.hasWebPassword(context)
    }

    /** 仅校验会话有效（改密/登出用） */
    private fun requireToken(session: IHTTPSession): Boolean {
        val token = tokenFromCookie(session) ?: return false
        return isValid(token)
    }

    private fun isValid(token: String): Boolean {
        val created = sessions[token] ?: return false
        if (System.currentTimeMillis() - created > sessionTtlMs) {
            sessions.remove(token)
            return false
        }
        return true
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        sessions[token] = System.currentTimeMillis()
        return token
    }

    private fun tokenFromCookie(session: IHTTPSession): String? {
        val cookie = session.headers["cookie"] ?: return null
        return cookie.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("sc_token=") }
            ?.removePrefix("sc_token=")
            ?.takeIf { it.isNotBlank() }
    }

    private fun bodyJson(session: IHTTPSession): JSONObject {
        // 实测 NanoHTTPD 2.3.1 的 parseBody 对 application/json 不填充 parms，
        // 统一从 inputStream 读原始 body（parseBody 后流可能已消费，故用 parms 兜底）。
        val raw = session.parms["postData"]
        if (!raw.isNullOrBlank()) {
            try { return JSONObject(raw) } catch (_: Exception) {}
        }
        val body = try {
            // 按 Content-Length 读；不能用 use{} 关闭流，否则 NanoHTTPD 提前断连
            val len = session.headers["content-length"]?.toIntOrNull() ?: 0
            if (len > 0) {
                val bytes = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = session.inputStream.read(bytes, off, len - off)
                    if (n < 0) break
                    off += n
                }
                String(bytes, 0, off, Charsets.UTF_8)
            } else ""
        } catch (e: Exception) {
            android.util.Log.w("ConfigApi", "读取 body 失败: ${e.message}")
            ""
        }
        if (body.isNotBlank()) {
            try { return JSONObject(body) } catch (_: Exception) {}
            // form-urlencoded 兜底
            val obj = JSONObject()
            body.split("&").forEach { pair ->
                val kv = pair.split("=", limit = 2)
                if (kv.size == 2) obj.put(kv[0], java.net.URLDecoder.decode(kv[1], "UTF-8"))
            }
            return obj
        }
        val obj = JSONObject()
        session.parms.forEach { (k, v) -> if (k != "postData") obj.put(k, v) }
        return obj
    }

    private fun html(content: String): Response {
        val res = NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", content)
        res.addHeader("Cache-Control", "no-store")
        res.addHeader("X-Content-Type-Options", "nosniff")
        return res
    }

    private fun json(status: Int, obj: JSONObject): Response {
        val st = when (status) {
            200 -> Response.Status.OK
            400 -> Response.Status.BAD_REQUEST
            401 -> Response.Status.UNAUTHORIZED
            else -> Response.Status.INTERNAL_ERROR
        }
        val res = NanoHTTPD.newFixedLengthResponse(st, "application/json; charset=utf-8", obj.toString())
        res.addHeader("Cache-Control", "no-store")
        res.addHeader("X-Content-Type-Options", "nosniff")
        return res
    }

    private fun unauthorized(): Response =
        json(401, JSONObject().put("ok", false).put("msg", "登录已过期，请重新登录"))
}
