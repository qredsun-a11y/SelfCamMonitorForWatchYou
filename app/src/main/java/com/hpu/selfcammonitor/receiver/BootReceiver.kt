package com.hpu.selfcammonitor.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.service.CameraService
import com.hpu.selfcammonitor.ui.MainActivity

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("camera_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("boot_start", false)) {
            // 启动服务
            if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
                // 启动 CameraService
                val serviceIntent = Intent(context, CameraService::class.java)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                } catch (e: Exception) {
                    // Android 14+ 限制从后台（含开机广播）启动 camera/microphone 类型前台服务，
                    // 发一条通知引导用户手动打开 App，而不是静默失败
                    Log.e("BootReceiver", "开机自启失败：系统限制后台启动摄像头前台服务", e)
                    notifyAutoStartBlocked(context)
                }
            }
        }
    }

    /** 开机自启被系统限制时，发通知引导用户手动启动监控 */
    private fun notifyAutoStartBlocked(context: Context) {
        try {
            val channelId = "watchyou_boot_hint"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java)
                if (manager?.getNotificationChannel(channelId) == null) {
                    manager?.createNotificationChannel(
                        NotificationChannel(
                            channelId, "开机自启提示", NotificationManager.IMPORTANCE_LOW
                        ).apply { description = "系统限制后台启动时的引导通知" }
                    )
                }
            }
            val openApp = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_movie)
                .setContentTitle("监控未能自动启动")
                .setContentText("系统限制了开机自启，请点此打开 App 启动监控")
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .build()
            val manager = context.getSystemService(NotificationManager::class.java)
            manager?.notify(2001, notification)
        } catch (e: Exception) {
            Log.w("BootReceiver", "发送开机自启提示通知失败", e)
        }
    }
}