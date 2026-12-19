package com.neoclash.debug

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.neoclash.NeoClashApp
import com.neoclash.go.neoclashcore.Neoclashcore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Debug-only ADB automation hook guarded by android.permission.DUMP so only shell (UID 2000)
 * can seed an offline test profile and inspect in-process CoreController state.
 */
class DebugBootstrapReceiver : BroadcastReceiver() {

    private val json = Json { encodeDefaults = true }

    @Serializable
    private data class BootstrapResponse(
        val token: String,
        val profileId: String
    )

    @Serializable
    private data class StatusResponse(
        val state: String,
        val port: Int,
        val goRunning: Boolean,
        val profile: String?,
        val error: String?
    )

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != ACTION_BOOTSTRAP && action != ACTION_STATUS) return

        val app = context.applicationContext as NeoClashApp
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val payload = when (action) {
                    ACTION_BOOTSTRAP -> handleBootstrap(app)
                    ACTION_STATUS -> handleStatus(app)
                    else -> ""
                }
                pendingResult.setResult(Activity.RESULT_OK, payload, null)
            } catch (t: Throwable) {
                pendingResult.setResult(
                    Activity.RESULT_CANCELED,
                    """{"error":${json.encodeToString(t.message ?: t.javaClass.simpleName)}}""",
                    null
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleBootstrap(app: NeoClashApp): String {
        val existing = app.profileRepository.profiles.value
            .firstOrNull { it.name == TEST_PROFILE_NAME }
        val profile = existing ?: app.profileRepository.importRawYaml(TEST_PROFILE_NAME, TEST_YAML)
        app.preferences.setActiveProfileId(profile.id)
        val token = app.preferences.setExternalBroadcastEnabled(true)
        return json.encodeToString(BootstrapResponse(token = token, profileId = profile.id))
    }

    private fun handleStatus(app: NeoClashApp): String {
        val st = app.coreController.status.value
        return json.encodeToString(
            StatusResponse(
                state = st.state.name,
                port = st.controllerPort,
                goRunning = Neoclashcore.isRunning(),
                profile = st.activeProfileName,
                error = st.lastError
            )
        )
    }

    companion object {
        const val ACTION_BOOTSTRAP = "com.neoclash.debug.BOOTSTRAP"
        const val ACTION_STATUS = "com.neoclash.debug.STATUS"
        private const val TEST_PROFILE_NAME = "ADB-AutoVerify"

        // DIRECT comes first in PROXY so automated device tests keep normal LAN/ADB/internet
        // connectivity while exercising ConfigPatcher's lazy/interval clamping and bundled Country.mmdb.
        private const val TEST_YAML = """
proxies:
  - name: DummyLocal
    type: socks5
    server: 127.0.0.1
    port: 10809
proxy-groups:
  - name: PROXY
    type: select
    proxies:
      - DIRECT
      - DummyLocal
  - name: AutoCheck
    type: url-test
    url: https://www.gstatic.com/generate_204
    interval: 300
    proxies:
      - DummyLocal
rules:
  - GEOIP,CN,DIRECT
  - MATCH,PROXY
"""
    }
}
