package com.neoclash.service

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.neoclash.NeoClashApp
import com.neoclash.R
import com.neoclash.core.VpnState
import com.neoclash.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class NeoTileService : TileService() {

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private val shieldIcon: Icon by lazy { Icon.createWithResource(this, R.drawable.ic_tile_shield) }

    override fun onStartListening() {
        super.onStartListening()
        val core = (application as NeoClashApp).coreController
        observeJob?.cancel()
        observeJob = tileScope.launch {
            core.status
                .map { it.state to it.activeProfileName }
                .distinctUntilChanged()
                .collect { (state, profileName) ->
                    renderTile(state, profileName)
                }
        }
    }

    override fun onStopListening() {
        observeJob?.cancel()
        observeJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        // Prevent physical bystanders from disabling VPN from the lock-screen Quick Settings shade.
        if (isLocked) {
            unlockAndRun { handleTileToggle() }
        } else {
            handleTileToggle()
        }
    }

    private fun handleTileToggle() {
        val app = application as NeoClashApp
        val state = app.coreController.status.value.state

        when (state) {
            VpnState.ACTIVE, VpnState.STARTING -> {
                app.coreController.requestStop()
            }
            VpnState.STOPPED -> {
                val needsSetup = VpnService.prepare(this) != null ||
                    app.profileRepository.profiles.value.isEmpty()
                if (needsSetup) {
                    // API 34+ requires the PendingIntent overload; raw Intent throws UnsupportedOperationException.
                    val pending = PendingIntent.getActivity(
                        this,
                        0,
                        Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    startActivityAndCollapse(pending)
                } else {
                    NeoVpnService.start(this)
                }
            }
            VpnState.STOPPING -> Unit
        }
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    private fun renderTile(state: VpnState, profileName: String?) {
        val tile = qsTile ?: return
        tile.icon = shieldIcon
        when (state) {
            VpnState.ACTIVE -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "NeoClash"
                tile.subtitle = profileName ?: "运行中"
            }
            VpnState.STARTING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "NeoClash"
                tile.subtitle = "启动中..."
            }
            VpnState.STOPPING -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "NeoClash"
                tile.subtitle = "停止中..."
            }
            VpnState.STOPPED -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "NeoClash"
                tile.subtitle = "已停止"
            }
        }
        tile.updateTile()
    }
}
