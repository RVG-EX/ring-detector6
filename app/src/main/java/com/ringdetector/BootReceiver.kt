package com.ringdetector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 开机自启接收器：平板重启后自动恢复铃声检测服务
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = context.getSharedPreferences("ring_detector", Context.MODE_PRIVATE)
        val wasRunning = prefs.getBoolean("service_running", false)
        if (!wasRunning) return

        // 重新加载设置并启动服务
        val serviceIntent = Intent(context, RingDetectService::class.java).apply {
            action = "START"
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
