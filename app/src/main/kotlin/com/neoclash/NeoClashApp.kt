package com.neoclash

import android.app.Application
import com.neoclash.core.CoreController
import com.neoclash.core.MihomoApiClient
import com.neoclash.data.AppListRepository
import com.neoclash.data.AppPreferences
import com.neoclash.data.ProfileRepository
import com.neoclash.data.ProxySnapshotStore
import com.neoclash.go.neoclashcore.Neoclashcore
import com.neoclash.service.AutomationReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.concurrent.TimeUnit

class NeoClashApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Share one dispatcher and connection pool across loopback API calls and subscription fetches.
    private val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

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
        lateinit var controllerRef: CoreController
        profileRepository = ProfileRepository(
            context = this,
            baseHttpClient = sharedHttpClient,
            directSocketProtector = { socket -> controllerRef.protectSocket(socket) },
            physicalNetworkProvider = { controllerRef.currentPhysicalNetwork() },
            coreValidator = { yaml -> controllerRef.validateRawProfileYaml(yaml) }
        )
        appListRepository = AppListRepository(this)
        proxySnapshotStore = ProxySnapshotStore(this)
        controllerRef = CoreController(this, preferences, profileRepository)
        coreController = controllerRef
        apiClient = MihomoApiClient(
            portProvider = { coreController.status.value.controllerPort },
            secret = coreController.controllerSecret,
            baseHttpClient = sharedHttpClient
        )
        // Mirror broadcast gate into memory so disabled broadcasts drop synchronously without goAsync/IO wakeups.
        appScope.launch {
            preferences.settingsFlow
                .map { it.externalBroadcastEnabled }
                .distinctUntilChanged()
                .collect { enabled -> AutomationReceiver.broadcastGateState = enabled }
        }
        // Replay offline node pre-selections before publishing ACTIVE so early sockets cannot stay on stale nodes.
        coreController.attachPreActivateHook { profileId, controllerPort ->
            val pending = proxySnapshotStore.peekPendingSelections(profileId)
            val succeededGroups = HashSet<String>()
            for ((groupName, nodeName) in pending) {
                val ok = runCatching {
                    apiClient.selectProxy(groupName, nodeName, portOverride = controllerPort)
                    Neoclashcore.closeStaleGroupConnections(groupName, nodeName)
                }.isSuccess
                if (ok) succeededGroups += groupName
            }
            if (succeededGroups.isNotEmpty()) {
                proxySnapshotStore.removePendingSelections(profileId, succeededGroups)
            }
            runCatching {
                val fullSnapshot = apiClient.fetchProxies(includeGlobal = true, portOverride = controllerPort)
                proxySnapshotStore.saveLiveSnapshot(profileId, fullSnapshot)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            // Closing idle TLS sockets writes close_notify synchronously, causing NetworkOnMainThreadException on main.
            appScope.launch {
                sharedHttpClient.connectionPool.evictAll()
                coreController.trimMemoryIfInitialized()
            }
        }
    }
}
