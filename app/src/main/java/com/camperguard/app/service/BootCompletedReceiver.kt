package com.camperguard.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.camperguard.app.config.GuardConfig

/**
 * Automatically restores GuardService and re-arms the campervan if the phone
 * reboots or if realme UI aggressively killed the task while armed.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == "com.camperguard.app.ACTION_RESTART_GUARD"
        ) {
            val config = GuardConfig(context)
            if (config.wasArmedPersisted) {
                val svcIntent = Intent(context, GuardService::class.java).apply {
                    this.action = GuardService.ACTION_ARM_IMMEDIATE
                }
                ContextCompat.startForegroundService(context, svcIntent)
            }
        }
    }
}
