package com.ringdetector

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager

class MainActivity : AppCompatActivity() {

    private lateinit var ntfyTopicInput: EditText
    private lateinit var modeSpinner: Spinner
    private lateinit var telegramTokenInput: EditText
    private lateinit var telegramChatInput: EditText
    private lateinit var telegramGroup: LinearLayout
    private lateinit var cooldownBar: SeekBar
    private lateinit var cooldownLabel: TextView
    private lateinit var testBtn: Button
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var statusText: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var batteryHintGroup: LinearLayout
    private lateinit var batteryStatusText: TextView

    private var isServiceRunning = false
    private val broadcastReceiver = RingDetectReceiver()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 绑定视图
        ntfyTopicInput = findViewById(R.id.ntfy_topic)
        modeSpinner = findViewById(R.id.notify_mode)
        telegramTokenInput = findViewById(R.id.telegraph_token)
        telegramChatInput = findViewById(R.id.telegraph_chat_id)
        telegramGroup = findViewById(R.id.telegraph_group)
        cooldownBar = findViewById(R.id.sensitivity)
        cooldownLabel = findViewById(R.id.sensitivity_label)
        testBtn = findViewById(R.id.btn_test)
        startBtn = findViewById(R.id.btn_start)
        stopBtn = findViewById(R.id.btn_stop)
        statusText = findViewById(R.id.status_text)
        levelBar = findViewById(R.id.level_bar)
        batteryHintGroup = findViewById(R.id.battery_hint_group)
        batteryStatusText = findViewById(R.id.battery_status_text)

        // 恢复设置
        val prefs = getSharedPreferences("ring_detector", MODE_PRIVATE)
        ntfyTopicInput.setText(prefs.getString("ntfy_topic", "my-phone-ring"))
        val mode = prefs.getString("notification_mode", "ntfy")
        modeSpinner.setSelection(when (mode) {
            "telegram" -> 1; "both" -> 2; else -> 0
        })
        telegramTokenInput.setText(prefs.getString("telegram_token", ""))
        telegramChatInput.setText(prefs.getString("telegram_chat_id", ""))
        cooldownBar.progress = prefs.getInt("cooldown_seconds", 10)
        cooldownLabel.text = "冷却间隔：${cooldownBar.progress} 秒"
        updateTelegramVisibility()

        // 恢复服务运行状态
        isServiceRunning = prefs.getBoolean("service_running", false)
        updateUiForServiceState()

        // Spinner：通知模式切换
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: android.view.View?,
                                        position: Int, id: Long) {
                updateTelegramVisibility()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // SeekBar：冷却间隔
        cooldownBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                cooldownLabel.text = "冷却间隔：${progress.coerceAtLeast(1)} 秒"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 按钮事件
        testBtn.setOnClickListener { sendTestNotification() }
        startBtn.setOnClickListener { startDetection() }
        stopBtn.setOnClickListener { stopDetection() }

        // 电池优化引导
        updateBatteryOptimizationHint()
        batteryHintGroup.setOnClickListener { openBatteryOptimizationSettings() }

        // 权限
        requestPermissions()
    }

    override fun onResume() {
        super.onResume()
        // 注册广播接收器
        val filter = IntentFilter().apply {
            addAction(RingDetectService.ACTION_STATUS_UPDATE)
            addAction(RingDetectService.ACTION_LEVEL_UPDATE)
            addAction(RingDetectService.ACTION_RING_DETECTED)
            addAction(RingDetectService.ACTION_TEST_RESULT)
        }
        LocalBroadcastManager.getInstance(this)
            .registerReceiver(broadcastReceiver, filter)

        // 刷新电池优化状态
        updateBatteryOptimizationHint()
        // 刷新服务运行状态
        isServiceRunning = getSharedPreferences("ring_detector", MODE_PRIVATE)
            .getBoolean("service_running", false)
        updateUiForServiceState()
    }

    override fun onPause() {
        super.onPause()
        // 取消注册
        try {
            LocalBroadcastManager.getInstance(this)
                .unregisterReceiver(broadcastReceiver)
        } catch (e: Exception) {
            // 已取消注册，忽略
        }
    }

    // ---------- 广播接收 ----------

    inner class RingDetectReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                RingDetectService.ACTION_STATUS_UPDATE -> {
                    val status = intent.getStringExtra("status") ?: return
                    isServiceRunning = status == "running"
                    updateUiForServiceState()
                }
                RingDetectService.ACTION_LEVEL_UPDATE -> {
                    val level = intent.getFloatExtra("level", 0f)
                    levelBar.progress = (level * 100).toInt().coerceIn(0, 100)
                }
                RingDetectService.ACTION_RING_DETECTED -> {
                    val time = intent.getStringExtra("time") ?: ""
                    Toast.makeText(this@MainActivity,
                        "铃声已检测到！通知已发送 ($time)", Toast.LENGTH_LONG).show()
                }
                RingDetectService.ACTION_TEST_RESULT -> {
                    val success = intent.getBooleanExtra("success", false)
                    val mode = intent.getStringExtra("mode") ?: "ntfy"
                    if (success) {
                        Toast.makeText(this@MainActivity,
                            "测试通知发送成功！\n请在手机/电脑上检查是否收到通知",
                            Toast.LENGTH_LONG).show()
                    } else {
                        val hint = when (mode) {
                            "telegram" -> "请检查 Token 和 Chat ID 是否正确"
                            "both" -> "请检查 ntfy 主题名和 Telegram 配置"
                            else -> "请检查 ntfy.sh 主题名，并确保网络连接正常"
                        }
                        Toast.makeText(this@MainActivity,
                            "测试通知发送失败\n$hint", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    // ---------- UI ----------

    private fun updateTelegramVisibility() {
        val pos = modeSpinner.selectedItemPosition
        telegramGroup.visibility = if (pos == 1 || pos == 2)
            android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun updateUiForServiceState() {
        if (isServiceRunning) {
            statusText.text = "状态：运行中"
            startBtn.isEnabled = false
            stopBtn.isEnabled = true
        } else {
            statusText.text = "状态：已停止"
            startBtn.isEnabled = true
            stopBtn.isEnabled = false
            levelBar.progress = 0
        }
    }

    private fun updateBatteryOptimizationHint() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val isIgnoring = pm.isIgnoringBatteryOptimizations(packageName)
            if (isIgnoring) {
                batteryHintGroup.visibility = android.view.View.GONE
            } else {
                batteryHintGroup.visibility = android.view.View.VISIBLE
                batteryStatusText.text = "为提高检测可靠性，建议将本应用加入电池优化白名单（点击设置）"
            }
        } else {
            batteryHintGroup.visibility = android.view.View.GONE
        }
    }

    private fun openBatteryOptimizationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = android.net.Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (e: Exception) {
                // 部分设备不支持直接跳转，打开应用详情
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = android.net.Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (e2: Exception) {
                    Toast.makeText(this, "请手动在系统设置中将本应用加入电池优化白名单",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ---------- 权限 ----------

    private fun requestPermissions() {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.RECORD_AUDIO)

        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
        }
    }

    // ---------- 操作 ----------

    private fun saveSettings() {
        val prefs = getSharedPreferences("ring_detector", MODE_PRIVATE)
        prefs.edit()
            .putString("ntfy_topic", ntfyTopicInput.text.toString().trim())
            .putString("notification_mode", when (modeSpinner.selectedItemPosition) {
                1 -> "telegram"; 2 -> "both"; else -> "ntfy"
            })
            .putString("telegram_token", telegramTokenInput.text.toString().trim())
            .putString("telegram_chat_id", telegramChatInput.text.toString().trim())
            .putInt("cooldown_seconds", cooldownBar.progress.coerceAtLeast(1))
            .apply()
    }

    private fun sendTestNotification() {
        saveSettings()

        // 发送 TEST action 到服务（服务会自动启动并发送测试通知）
        val service = Intent(this, RingDetectService::class.java).apply {
            action = "TEST"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(service)
        } else {
            startService(service)
        }
        Toast.makeText(this, "正在发送测试通知...", Toast.LENGTH_SHORT).show()
    }

    private fun startDetection() {
        saveSettings()
        isServiceRunning = true
        updateUiForServiceState()

        val service = Intent(this, RingDetectService::class.java).apply {
            action = "START"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(service)
        } else {
            startService(service)
        }
        Toast.makeText(this, "开始监听铃声...", Toast.LENGTH_SHORT).show()
    }

    private fun stopDetection() {
        isServiceRunning = false
        updateUiForServiceState()

        val service = Intent(this, RingDetectService::class.java).apply {
            action = "STOP"
        }
        // 通知服务停止
        try {
            startService(service)
        } catch (e: Exception) {
            // 服务可能已停止
        }
        stopService(service)
        Toast.makeText(this, "监听已停止", Toast.LENGTH_SHORT).show()
    }
}
