package com.xiaoyun.autocontinue

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.ClipboardManager
import android.content.ClipData
import android.app.AlarmManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    companion object {
        private const val REQUEST_SCREEN_CAPTURE = 7311
        private const val REQUEST_EXPORT_LOG = 7312
    }
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var logs: TextView
    private lateinit var toggle: Button
    private lateinit var accessibilityButton: Button
    private lateinit var visualButton: Button
    private lateinit var researchButton: Button
    private lateinit var watchdogButton: Button
    private var latestExportText: String = ""

    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing) { refreshUi(); uiHandler.postDelayed(this, 1000L) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AutoState.initialize(applicationContext)
        if (AutoState.running) Watchdog.schedule(applicationContext)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7313)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(TextView(this).apply { text = "小云自动续聊"; textSize = 26f })
        root.addView(TextView(this).apply { text = "V1.3.3 · 自动跟随与稳定性优化"; textSize = 15f })
        root.addView(TextView(this).apply {
            text = "无障碍读取界面结构；屏幕视觉识别需你单独授权。画面只在本机分析，不上传。"
            textSize = 14f
        })
        status = TextView(this).apply { textSize = 15f; setPadding(0, 12, 0, 12) }
        root.addView(status)
        accessibilityButton = Button(this).apply {
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(accessibilityButton)
        visualButton = Button(this).apply {
            setOnClickListener {
                if (VisualState.captureRunning) {
                    startService(Intent(this@MainActivity, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_STOP))
                } else {
                    val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    @Suppress("DEPRECATION")
                    startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN_CAPTURE)
                }
            }
        }
        root.addView(visualButton)
        toggle = Button(this).apply {
            setOnClickListener {
                if (AutoState.running) {
                    AutoState.stop(context = this@MainActivity)
                    startService(Intent(this@MainActivity, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_STOP))
                    startService(Intent(this@MainActivity, AlarmAlertService::class.java).setAction(AlarmAlertService.ACTION_STOP))
                } else if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    AutoState.log("启动失败：请先允许通知权限，以确保运行状态和异常提醒可见")
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7313)
                } else if (isAccessibilityEnabled()) {
                    AutoState.start(this@MainActivity)
                    ChatAccessibilityService.requestImmediatePoll()
                } else AutoState.log("启动失败：请先开启小云无障碍服务")
                refreshUi()
            }
        }
        root.addView(toggle)
        root.addView(Button(this).apply {
            text = "确认已发送：清除待发送记录"
            setOnClickListener {
                ChatAccessibilityService.confirmPendingSentByUser()
                refreshUi()
            }
        })
        root.addView(Button(this).apply {
            text = "确认未发送且输入框仍是原文：允许重试"
            setOnClickListener {
                ChatAccessibilityService.allowRetryAfterUserReview()
                refreshUi()
            }
        })
        root.addView(Button(this).apply {
            text = "确认未发送且页面没有原文：清除事务"
            setOnClickListener {
                ChatAccessibilityService.discardPendingNotSentByUser()
                refreshUi()
            }
        })
        root.addView(Button(this).apply {
            text = "紧急停止"
            setOnClickListener {
                AutoState.stop("用户触发紧急停止", this@MainActivity)
                startService(Intent(this@MainActivity, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_STOP))
                refreshUi()
            }
        })
        researchButton = Button(this).apply {
            setOnClickListener {
                if (AutoState.researchMode && AutoState.researchPaused) AutoState.resumeResearch(this@MainActivity)
                else AutoState.setResearchMode(!AutoState.researchMode)
                refreshUi()
            }
        }
        root.addView(researchButton)
        root.addView(Button(this).apply {
            text = "复制全部日志"
            setOnClickListener {
                val value = AutoState.logText()
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("小云运行日志", value))
                AutoState.log("日志已复制到剪贴板")
                refreshUi()
            }
        })
        root.addView(Button(this).apply {
            text = "导出日志 TXT"
            setOnClickListener {
                latestExportText = AutoState.logText()
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, "xiaoyun-log-${System.currentTimeMillis()}.txt")
                }
                startActivityForResult(intent, REQUEST_EXPORT_LOG)
            }
        })
        watchdogButton = Button(this).apply {
            text = "检查精准闹钟权限"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= 31) {
                    val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
                    if (!alarm.canScheduleExactAlarms()) {
                        try { startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).setData(Uri.parse("package:$packageName"))) }
                        catch (_: Exception) { AutoState.log("无法打开精准闹钟权限页面，请在系统应用设置中允许闹钟和提醒") }
                    } else AutoState.log("精准闹钟权限已允许")
                } else AutoState.log("当前 Android 版本不需要单独申请精准闹钟权限")
                refreshUi()
            }
        }
        root.addView(watchdogButton)
        root.addView(TextView(this).apply { text = "运行日志（最新在上）"; textSize = 17f; setPadding(0, 14, 0, 6) })
        logs = TextView(this).apply { textSize = 12f; setTextIsSelectable(true) }
        logs.minHeight = (180 * resources.displayMetrics.density).toInt()
        root.addView(logs, LinearLayout.LayoutParams(-1, -2))
        val pageScroll = ScrollView(this).apply { addView(root) }
        setContentView(pageScroll)
        refreshUi()
    }

    @Deprecated("Deprecated in Android API; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_EXPORT_LOG && resultCode == RESULT_OK && data != null) {
            try {
                val outputUri = data.data
                    ?: throw IllegalStateException("未获取到导出文件 URI")
                contentResolver.openOutputStream(outputUri)?.use {
                    it.write(latestExportText.toByteArray(Charsets.UTF_8))
                }
                AutoState.log("日志 TXT 已导出")
            } catch (e: Exception) {
                AutoState.log("日志导出失败：${e.localizedMessage ?: e.javaClass.simpleName}")
            }
            refreshUi()
            return
        }
        if (requestCode == REQUEST_SCREEN_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                }
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            } else AutoState.log("你取消了屏幕捕获授权；视觉识别未启动")
            refreshUi()
        }
    }

    override fun onResume() {
        super.onResume(); refreshUi(); uiHandler.removeCallbacks(refreshRunnable); uiHandler.post(refreshRunnable)
    }
    override fun onPause() { uiHandler.removeCallbacks(refreshRunnable); super.onPause() }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, ChatAccessibilityService::class.java).flattenToString()
        val enabledServices = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun refreshUi() {
        if (!::status.isInitialized) return
        val authorized = isAccessibilityEnabled()
        val connected = ChatAccessibilityService.isConnected()
        val accessState = when { !authorized -> "未授权（系统开关关闭）"; connected -> "已授权，服务已连接"; else -> "已授权，但服务尚未连接" }
        val alarmAccess = if (Build.VERSION.SDK_INT >= 31) {
            val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (alarm.canScheduleExactAlarms()) "精准闹钟已授权" else "精准闹钟未授权（可能延迟）"
        } else "系统闹钟可用"
        status.text = "无障碍授权：$accessState\n服务实例：${if (connected) "已连接" else "未连接"}\n屏幕视觉识别：${if (VisualState.captureRunning) "运行中" else "未启动"}\n自动续聊：${if (AutoState.running) "运行中" else "已停止"}\n待发送事务：${if (PendingSendStore.load(applicationContext) != null) "存在（需按实际页面状态确认）" else "无"}\n异常监控：${if (AutoState.running) "5分钟监控中" else "未启动"}\n闹钟权限：$alarmAccess\n当前状态：${AutoState.lastStatus}"
        accessibilityButton.text = if (authorized) "关闭无障碍模式（前往系统设置）" else "开启无障碍模式（前往系统设置）"
        visualButton.text = if (VisualState.captureRunning) "停止屏幕视觉识别" else "开启屏幕视觉识别（需要系统授权）"
        toggle.text = if (AutoState.running) "停止自动续聊" else "启动自动续聊"
        toggle.isEnabled = authorized || AutoState.running
        researchButton.text = when {
            AutoState.researchMode && AutoState.researchPaused -> "暖剧研究已暂停（点击恢复研究）"
            AutoState.researchMode -> "当前：暖剧项目研究模式（点击切换普通续聊）"
            else -> "当前：普通续聊模式（点击切换暖剧研究）"
        }
        logs.text = AutoState.logText().ifBlank { "暂无日志。开启服务并启动后，操作记录会显示在这里。" }
    }
}
