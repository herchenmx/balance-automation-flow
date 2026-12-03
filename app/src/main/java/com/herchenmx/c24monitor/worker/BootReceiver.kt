package com.herchenmx.c24monitor.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.herchenmx.c24monitor.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        CoroutineScope(Dispatchers.IO).launch {
            val prefs = AppPreferences(context)
            val enabled = prefs.observe(AppPreferences.Keys.POLLING_ENABLED).first() ?: false
            val interval = prefs.get(AppPreferences.Keys.POLL_INTERVAL_MINUTES) ?: 60
            if (enabled) {
                WorkScheduler.schedule(context, interval)
            }
        }
    }
}
