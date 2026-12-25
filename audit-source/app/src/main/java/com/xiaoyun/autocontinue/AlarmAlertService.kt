package com.xiaoyun.autocontinue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Looped alarm sound remains active until the user explicitly stops it. */
class AlarmAlertService : Service() {
    companion object {
        const val ACTION_START = "com.xiaoyun.autocontinue.ALARM_START"
        const val ACTION_STOP = "com.xiaoyun.autocontinue.ALARM_STOP"
        private const val CHANNEL = "xiaoyun_failure_alarm"
        private const val NOTIFICATION_ID = 7320
    }

    private var player: MediaPlayer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAlarm()
            return START_NOT_STICKY
        }
        createChannel()
        val stopIntent = PendingIntent.getService(
            this, 7321, Intent(this, AlarmAlertService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("小云运行异常")
            .setContentText("连续5分钟没有检测到有效进展，请检查小云运行状态。点击按钮停止闹钟。")
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_lock_idle_alarm),
                "停止闹钟", stopIntent
            ).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else startForeground(NOTIFICATION_ID, notification)
        if (player == null) startAlarmSound()
        return START_STICKY
    }

    private fun startAlarmSound() {
        val uri: Uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: return
        try {
            player = MediaPlayer().apply {
                setWakeMode(this@AlarmAlertService, PowerManager.PARTIAL_WAKE_LOCK)
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build())
                setDataSource(applicationContext, uri)
                isLooping = true
                setOnErrorListener { _, _, _ -> stopAlarm(); true }
                prepare()
                start()
            }
        } catch (e: Exception) {
            AutoState.log("闹钟声音启动失败：${e.localizedMessage ?: e.javaClass.simpleName}")
            stopAlarm()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL) == null) {
                val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                val channel = NotificationChannel(CHANNEL, "小云故障闹钟", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "小云连续5分钟没有检测到有效进展时提醒"
                    setSound(sound, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 700, 350, 700)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun stopAlarm() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        super.onDestroy()
    }
}
