package com.neoclash.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.neoclash.NeoClashApp
import com.neoclash.core.VpnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.security.MessageDigest

class AutomationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != ACTION_CONNECT && action != ACTION_DISCONNECT && action != ACTION_RELOAD) {
            return
        }
        // Short-circuit synchronously only after DataStore explicitly confirmed broadcasts are disabled;
        // null means cold-start load is still in flight so we fall through to goAsync().
        if (shouldShortCircuitSynchronously(broadcastGateState)) {
            return
        }

        val app = context.applicationContext as NeoClashApp
        val providedToken = intent.getStringExtra(EXTRA_TOKEN)
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = app.preferences.currentSettings()
                broadcastGateState = settings.externalBroadcastEnabled
                if (!isAuthorized(settings.externalBroadcastEnabled, settings.externalBroadcastToken, providedToken)) {
                    return@launch
                }

                when (action) {
                    ACTION_DISCONNECT -> app.coreController.requestStop()
                    ACTION_RELOAD -> {
                        if (app.coreController.status.value.state == VpnState.ACTIVE) {
                            NeoVpnService.reload(context.applicationContext)
                        }
                    }
                    ACTION_CONNECT -> {
                        val prepared = VpnService.prepare(context.applicationContext) == null
                        val hasProfile = app.profileRepository.profiles.value.isNotEmpty()
                        val st = app.coreController.status.value.state
                        if (prepared && hasProfile && st == VpnState.STOPPED) {
                            runCatching { NeoVpnService.start(context.applicationContext) }
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_CONNECT = "com.neoclash.action.CONNECT"
        const val ACTION_DISCONNECT = "com.neoclash.action.DISCONNECT"
        const val ACTION_RELOAD = "com.neoclash.action.RELOAD"
        const val EXTRA_TOKEN = "token"

        @Volatile
        var broadcastGateState: Boolean? = null

        fun shouldShortCircuitSynchronously(gateState: Boolean?): Boolean = gateState == false

        fun isAuthorized(enabled: Boolean, expectedToken: String, providedToken: String?): Boolean {
            if (!enabled || expectedToken.isBlank() || providedToken.isNullOrBlank()) {
                return false
            }
            return MessageDigest.isEqual(
                expectedToken.toByteArray(Charsets.UTF_8),
                providedToken.toByteArray(Charsets.UTF_8)
            )
        }
    }
}
