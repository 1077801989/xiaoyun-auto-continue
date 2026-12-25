package com.xiaoyun.autocontinue

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** AlarmManager-backed watchdog survives ordinary app-process death. */
object Watchdog {
    const val TIMEOUT_MS = 5 * 60 * 1000L
    private const val REQUEST_CODE = 7319

    fun schedule(context: Context) {
        scheduleAt(context, System.currentTimeMillis() + TIMEOUT_MS)
    }

    fun scheduleAt(context: Context, at: Long) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = pendingIntent(context)
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
                } else {
                    alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
                    AutoState.logOncePerChange("系统未授予精确闹钟权限；5分钟监控可能延迟")
                }
            } else alarm.setExact(AlarmManager.RTC_WAKEUP, at, pending)
        } catch (e: Exception) {
            alarm.set(AlarmManager.RTC_WAKEUP, at, pending)
            AutoState.log("看门狗闹钟设置失败，已使用系统普通闹钟：${e.javaClass.simpleName}")
        }
    }

    fun scheduleIfRunning() {
        // Progress timestamps are persisted continuously. The existing one-shot alarm
        // checks them; rescheduling on every OCR frame would waste battery and hit OS limits.
    }

    fun cancel(context: Context) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.cancel(pendingIntent(context))
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST_CODE, Intent(context, WatchdogReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}


class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        AutoState.initialize(app)
        if (!AutoState.running) return
        val staleFor = System.currentTimeMillis() - AutoState.lastProgressAt
        if (staleFor >= Watchdog.TIMEOUT_MS) {
            AutoState.log("异常监控：连续5分钟没有有效进展，触发闹钟提醒")
            val alert = Intent(app, AlarmAlertService::class.java).setAction(AlarmAlertService.ACTION_START)
            try {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(alert) else app.startService(alert)
            } catch (e: Exception) {
                AutoState.log("无法启动前台故障闹钟：${e.javaClass.simpleName}；请打开小云检查通知和后台运行权限")
            }
        } else {
            Watchdog.scheduleAt(app, AutoState.lastProgressAt + Watchdog.TIMEOUT_MS)
        }
    }
}
