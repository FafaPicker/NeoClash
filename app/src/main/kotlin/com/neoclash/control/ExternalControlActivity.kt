package com.neoclash.control

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import com.neoclash.NeoClashApp
import com.neoclash.core.VpnState
import com.neoclash.service.NeoVpnService
import com.neoclash.ui.MainActivity

/**
 * Zero-animation translucent control trampoline invoked by One UI Modes & Routines App Shortcuts
 * via system LauncherApps (allowing android:exported="false" to block arbitrary 3rd-party callers).
 */
class ExternalControlActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        super.onCreate(savedInstanceState)

        handleControlIntent(intent?.action)
        finishWithoutAnimation()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleControlIntent(intent?.action)
        finishWithoutAnimation()
    }

    private fun handleControlIntent(action: String?) {
        val app = application as NeoClashApp
        val currentState = app.coreController.status.value.state

        val wantConnect = when (action) {
            ACTION_CONNECT -> true
            ACTION_DISCONNECT -> false
            ACTION_TOGGLE -> currentState == VpnState.STOPPED || currentState == VpnState.STOPPING
            else -> return
        }

        if (!wantConnect) {
            // Crucial short-circuit: never call startForegroundService() when already STOPPED,
            // otherwise Android throws ForegroundServiceDidNotStartInTimeException after 5s.
            if (currentState == VpnState.ACTIVE || currentState == VpnState.STARTING) {
                app.coreController.requestStop()
            }
            return
        }

        if (currentState == VpnState.ACTIVE || currentState == VpnState.STARTING) {
            return
        }

        val needsUserSetup = VpnService.prepare(this) != null ||
            app.profileRepository.profiles.value.isEmpty()
        if (needsUserSetup) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            return
        }

        NeoVpnService.start(applicationContext)
    }

    private fun finishWithoutAnimation() {
        finish()
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
    }

    companion object {
        const val ACTION_CONNECT = "com.neoclash.shortcut.CONNECT"
        const val ACTION_DISCONNECT = "com.neoclash.shortcut.DISCONNECT"
        const val ACTION_TOGGLE = "com.neoclash.shortcut.TOGGLE"
    }
}
