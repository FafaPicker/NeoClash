package com.neoclash

import android.app.Application
import com.neoclash.core.CoreController
import com.neoclash.core.MihomoApiClient
import com.neoclash.data.AppListRepository
import com.neoclash.data.AppPreferences
import com.neoclash.data.ProfileRepository
import com.neoclash.data.ProxySnapshotStore

class NeoClashApp : Application() {

    lateinit var preferences: AppPreferences
        private set

    lateinit var profileRepository: ProfileRepository
        private set

    lateinit var appListRepository: AppListRepository
        private set

    lateinit var proxySnapshotStore: ProxySnapshotStore
        private set

    lateinit var coreController: CoreController
        private set

    lateinit var apiClient: MihomoApiClient
        private set

    override fun onCreate() {
        super.onCreate()
        preferences = AppPreferences(this)
        profileRepository = ProfileRepository(this)
        appListRepository = AppListRepository(this)
        proxySnapshotStore = ProxySnapshotStore(this)
        coreController = CoreController(this, preferences, profileRepository)
        apiClient = MihomoApiClient(
            portProvider = { coreController.status.value.controllerPort },
            secret = coreController.controllerSecret
        )
        // Replay any offline node pre-selections immediately after mihomo becomes ACTIVE
        // and refresh the cached snapshot for future offline browsing.
        coreController.attachPostStartHook { profileId ->
            val pending = proxySnapshotStore.consumePendingSelections(profileId)
            for ((groupName, nodeName) in pending) {
                runCatching { apiClient.selectProxy(groupName, nodeName) }
            }
            runCatching {
                val fullSnapshot = apiClient.fetchProxies(includeGlobal = true)
                proxySnapshotStore.saveLiveSnapshot(profileId, fullSnapshot)
            }
        }
    }
}
