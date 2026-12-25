package com.xiaoyun.autocontinue

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        AutoState.initialize(context.applicationContext)
        if (AutoState.running) AutoState.suspendAfterReboot(context.applicationContext)
    }
}
