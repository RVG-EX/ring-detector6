package com.ringdetector

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*

class RingDetectService : Service() {

    private var detector: RingDetector? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    private var wakeLock: PowerManager.WakeLock? = null

    // 可配置项
    private var ntfyTopic = ""
    private var telegramToken = ""
    private var telegramChatId = ""
    private var notificationMode = "ntfy"
    private var lastAlertTime = 0L
    private var cooldownSeconds = 10

    // 当前音量电平
    private var currentLevel = 0f

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        reloadSettings()

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "RingDetector:WakeLock"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "START" -> startDetection()
            "STOP" -> stopSelf()
            "TEST" -> {
                reloadSettings()
                if (detector == null || detector?.isRunning != true) {
                    startDetection()
                }
                sendTestNotification()
            }
        }
        return START_STICKY
    }

    // ---------- 设置 ----------

    private fun reloadSettings() {
        val prefs = getSharedPreferences("ring_detector", MODE_PRIVATE)
        ntfyTopic = prefs.getString("ntfy_topic", "my-phone-ring") ?: "my-phone-ring"
        telegramToken = prefs.getString("telegram_token", "") ?: ""
        telegramChatId = prefs.getString("telegram_chat_id", "") ?: ""
        notificationMode = prefs.getString("notification_mode", "ntfy") ?: "ntfy"
        cooldownSeconds = prefs.getInt("cooldown_seconds", 10)
    }

    // ---------- 检测 ----------

    private fun startDetection() {
        // 记录运行状态（用于开机自启恢复）
        getSharedPreferences("ring_detector", MODE_PRIVATE)
            .edit().putBoolean("service_running", true).apply()

        acquireWakeLock()

        val notification = buildNotification("监听中...", "麦克风正在检测铃声")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notification)
        }

        sendStatusBroadcast("running")

        detector = RingDetector(
            onRingDetected = { onRing() },
            onLevelUpdate = { level ->
                currentLevel = level
                updateNotificationLevel(level)
                sendLevelBroadcast(level)
            },
            onWakeLockRefresh = { acquireWakeLock() }
        )
        detector?.start(scope)
    }

    private fun acquireWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
            it.acquire(10 * 60 * 1000L) // 10分钟，之后由 onWakeLockRefresh 续期
        }
    }

    // ---------- 铃声触发 ----------

    private fun onRing() {
        val now = System.currentTimeMillis()
        if (now - lastAlertTime < cooldownSeconds * 1000L) return
        lastAlertTime = now

        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val message = "检测到电话铃声！\n时间：$timeStr"

        // 通知 Activity
        sendRingBroadcast(timeStr)

        // 发送远程通知
        when (notificationMode) {
            "ntfy" -> sendNtfy(message)
            "telegram" -> sendTelegram(message)
            "both" -> {
                sendNtfy(message)
                sendTelegram(message)
            }
        }

        // 更新前台通知
        val alertNotif = buildNotification("检测到铃声！", "已发送通知 ($timeStr)")
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, alertNotif)
    }

    // ---------- 测试通知 ----------

    private fun sendTestNotification() {
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val message = "测试通知\n时间：$timeStr\n\n如果你收到此消息，说明通知通道配置正确！"

        scope.launch {
            var success = false
            when (notificationMode) {
                "ntfy" -> success = sendNtfyBlocking(message)
                "telegram" -> success = sendTelegramBlocking(message)
                "both" -> {
                    val s1 = sendNtfyBlocking(message)
                    val s2 = sendTelegramBlocking(message)
                    success = s1 || s2
                }
            }

            // 反馈测试结果到 Activity
            val intent = Intent(ACTION_TEST_RESULT).apply {
                putExtra("success", success)
                putExtra("mode", notificationMode)
            }
            LocalBroadcastManager.getInstance(this@RingDetectService)
                .sendBroadcast(intent)
        }
    }

    // ---------- ntfy.sh ----------

    private fun sendNtfy(message: String) {
        scope.launch {
            sendWithRetry(3) {
                sendNtfyBlocking(message)
            }
        }
    }

    private suspend fun sendNtfyBlocking(message: String): Boolean {
        return try {
            val json = buildJsonPayload(message)
            val body = json.toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("https://ntfy.sh")
                .post(body)
                .build()
            val response = awaitOkHttp(request)
            response.close()
            response.isSuccessful
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ---------- Telegram ----------

    private fun sendTelegram(message: String) {
        if (telegramToken.isEmpty() || telegramChatId.isEmpty()) return
        scope.launch {
            sendWithRetry(3) {
                sendTelegramBlocking(message)
            }
        }
    }

    private suspend fun sendTelegramBlocking(message: String): Boolean {
        if (telegramToken.isEmpty() || telegramChatId.isEmpty()) return false
        return try {
            val encoded = java.net.URLEncoder.encode(message, "UTF-8")
            val url = "https://api.telegram.org/bot$telegramToken" +
                    "/sendMessage?chat_id=$telegramChatId&text=$encoded"
            val request = Request.Builder().url(url).get().build()
            val response = awaitOkHttp(request)
            response.close()
            response.isSuccessful
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ---------- 工具方法 ----------

    /**
     * 安全的 JSON 构建，防止 topic/message 中的特殊字符导致 JSON 解析失败
     */
    private fun buildJsonPayload(message: String): String {
        val escapedTopic = ntfyTopic
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
        val escapedMessage = message
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
        return """{"topic":"$escapedTopic","title":"电话铃声提醒","message":"$escapedMessage","priority":5}"""
    }

    /**
     * 带退避的网络重试（1s, 2s, 3s...）
     */
    private suspend fun sendWithRetry(maxRetries: Int, block: suspend () -> Boolean) {
        repeat(maxRetries) { attempt ->
            try {
                if (block()) return // 成功
            } catch (e: Exception) {
                e.printStackTrace()
            }
            if (attempt < maxRetries - 1) {
                delay(1000L * (attempt + 1)) // 递增退避
            }
        }
    }

    /**
     * 将 OkHttp 异步回调转为协程挂起函数
     */
    private suspend fun awaitOkHttp(request: Request): Response {
        return suspendCancellableCoroutine { continuation ->
            val call = okHttp.newCall(request)
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response)
                }
            })
            continuation.invokeOnCancellation { call.cancel() }
        }
    }

    // ---------- 广播（Service → Activity） ----------

    private fun sendStatusBroadcast(status: String) {
        val intent = Intent(ACTION_STATUS_UPDATE).apply {
            putExtra("status", status)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    private fun sendLevelBroadcast(level: Float) {
        val intent = Intent(ACTION_LEVEL_UPDATE).apply {
            putExtra("level", level)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    private fun sendRingBroadcast(timeStr: String) {
        val intent = Intent(ACTION_RING_DETECTED).apply {
            putExtra("time", timeStr)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    // ---------- 通知 ----------

    private fun updateNotificationLevel(level: Float) {
        val db = (level * 100).toInt()
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, buildNotification("监听中... 音量:$db%", "麦克风工作正常"))
    }

    private fun buildNotification(title: String, text: String): Notification {
        val stopIntent = Intent(this, MainActivity::class.java).apply {
            action = "STOP"
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "铃声检测",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "麦克风监听状态"
        }
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    // ---------- 生命周期 ----------

    override fun onDestroy() {
        detector?.stop()
        detector = null
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }

        // 清除运行状态
        getSharedPreferences("ring_detector", MODE_PRIVATE)
            .edit().putBoolean("service_running", false).apply()

        sendStatusBroadcast("stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "ring_detect_channel"

        // 广播 Action 常量
        const val ACTION_STATUS_UPDATE = "com.ringdetector.STATUS_UPDATE"
        const val ACTION_LEVEL_UPDATE = "com.ringdetector.LEVEL_UPDATE"
        const val ACTION_RING_DETECTED = "com.ringdetector.RING_DETECTED"
        const val ACTION_TEST_RESULT = "com.ringdetector.TEST_RESULT"
    }
}
