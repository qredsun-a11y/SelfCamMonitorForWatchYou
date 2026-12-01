package com.hpu.selfcammonitor.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.ui.MainActivity
import com.hpu.selfcammonitor.utils.MJPEGStreamer
import com.hpu.selfcammonitor.utils.RetentionCleaner

/**
 * HTTP 服务宿主：持有 NanoHTTPD(:8080)，随 App 打开常驻，与监控服务(CameraService)解耦。
 *
 * 关键约束：
 * - 8080 不依赖监控是否开启——用户打开 App 后配置页即可访问；
 * - MJPEGStreamer 是进程级单例，本服务只读帧、CameraService 负责推帧；
 * - 监控停止时单例不 close，预览页据 /status 的推流状态显示离线。
 */
class WebService : Service() {

    companion object {
        private const val TAG = "WebService"
        private const val PORT = 8080
        private const val NOTIFICATION_ID = 2
        private const val CHANNEL_ID = "selfcam_web_channel"
        const val ACTION_STOP = "com.hpu.selfcammonitor.action.WEB_STOP"
    }

    private lateinit var streamServer: StreamServer
    private var configReceiverRegistered = false

    private val prefs by lazy { getSharedPreferences("camera_prefs", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val retentionIntervalMs = 6 * 3600 * 1000L

    /** 保留期定时清理：启动后延迟 30 秒跑一次（避开启动高峰），之后每 6 小时 */
    private val retentionRunnable = object : Runnable {
        override fun run() {
            RetentionCleaner.runOnceAsync(applicationContext) { result ->
                Log.i(TAG, "定时清理结果: $result")
            }
            handler.postDelayed(this, retentionIntervalMs)
        }
    }

    /** 配置接口回调：服务启停与保留期清理 */
    private val configControl = object : ConfigApi.Control {
        override val serviceRunning: Boolean
            get() = CameraService.isRunning

        override fun startService() {
            val intent = Intent(this@WebService, CameraService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        override fun stopService() {
            // 与 MainActivity 一致：发 ACTION_STOP 走优雅停止；用 startService 而非 startForegroundService
            if (!CameraService.isRunning) return
            val intent = Intent(this@WebService, CameraService::class.java).apply {
                action = CameraService.ACTION_STOP
            }
            try {
                startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Web 发送停止指令失败", e)
                stopService(Intent(this@WebService, CameraService::class.java))
            }
        }

        override fun triggerRetentionClean(): String =
            RetentionCleaner.runOnce(this@WebService)
    }

    /** 配置热重载：HTTP 账号密码与推流开关从 prefs 重新读取，避免改完要重启 App */
    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            applyStreamConfig()
            Log.d(TAG, "收到配置热重载，已刷新 HTTP 认证与推流开关")
        }
    }

    override fun onCreate() {
        super.onCreate()
        streamServer = StreamServer(PORT, ConfigApi(applicationContext, configControl))
        streamServer.setMJPEGStreamer(MJPEGStreamer.INSTANCE)
        applyStreamConfig()

        createNotificationChannel()
        startAsForeground()

        if (!configReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                configReceiver,
                IntentFilter("com.hpu.selfcammonitor.RELOAD_CONFIG"),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            configReceiverRegistered = true
        }

        try {
            streamServer.start()
            Log.i(TAG, "HTTP server started on port $PORT")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start HTTP server", e)
            stopSelf()
        }

        // 保留期清理：延迟 30 秒首跑，之后每 6 小时
        handler.postDelayed(retentionRunnable, 30_000L)
    }

    private fun applyStreamConfig() {
        streamServer.username = prefs.getString("http_user", null)?.takeIf { it.isNotBlank() }
        streamServer.password = prefs.getString("http_pass", null)?.takeIf { it.isNotBlank() }
        streamServer.isMjpegEnabled = prefs.getBoolean("mjpeg_enabled", true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 重复 start 时刷新配置即可，不重启 HTTP 服务（端口占用会抛异常）
        if (::streamServer.isInitialized) applyStreamConfig()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(retentionRunnable)
        if (configReceiverRegistered) {
            try {
                unregisterReceiver(configReceiver)
            } catch (e: Exception) {
                Log.w(TAG, "注销配置广播失败", e)
            }
            configReceiverRegistered = false
        }
        if (::streamServer.isInitialized && streamServer.isAlive) {
            streamServer.stop()
        }
        // 不关闭 MJPEGStreamer：进程级单例，供本机预览与其它组件共用
        Log.i(TAG, "WebService destroyed")
    }

    private fun startAsForeground() {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_movie)
            .setContentTitle("SelfCam 配置服务")
            .setContentText("局域网访问 http://设备IP:8080/setting")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // 后台启动 FGS 受限时兜底，避免崩溃（用户主动打开 App 时通常不受影响）
            Log.w(TAG, "startForeground 失败", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager?.getNotificationChannel(CHANNEL_ID) == null) {
                manager?.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "配置服务", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }
}
