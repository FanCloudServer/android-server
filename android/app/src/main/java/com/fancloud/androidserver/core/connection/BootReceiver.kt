package com.fancloud.androidserver.core.connection

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.fancloud.androidserver.core.config.ServerConfigStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val config = ServerConfigStore(context).current
        if (config.autoStartOnBoot && config.isNtfyConfigured()) {
            UnifiedPushService.start(context)
        }
    }
}
