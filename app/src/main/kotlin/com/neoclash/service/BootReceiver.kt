package com.neoclash.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.neoclash.NeoClashApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as NeoClashApp
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = app.preferences.currentSettings()
                val ready = settings.bootAutoResume &&
                    VpnService.prepare(context.applicationContext) == null &&
                    app.profileRepository.profiles.value.isNotEmpty()
                if (ready) {
                    runCatching { NeoVpnService.start(context.applicationContext) }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
