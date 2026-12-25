package com.neoclash.core

import android.content.Context
import android.net.Network
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.neoclash.data.AppPreferences
import com.neoclash.data.KernelTunParams
import com.neoclash.data.ProfileRepository
import com.neoclash.data.ProxyMode
import com.neoclash.data.UserSettings
import com.neoclash.go.neoclashcore.Neoclashcore
import com.neoclash.go.neoclashcore.SocketProtector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

enum class VpnState {
    STOPPED,
    STARTING,
    ACTIVE,
    STOPPING
}

data class CoreStatus(
    val state: VpnState = VpnState.STOPPED,
    val controllerPort: Int = 0,
    val mixedPort: Int = 0,
    val activeProfileId: String? = null,
    val activeProfileName: String? = null,
    val connectedSinceEpochMs: Long? = null,
    val isPrivateDnsActive: Boolean = false,
    val lastError: String? = null
)

class CoreController(
    private val appContext: Context,
    private val preferences: AppPreferences,
    private val profileRepository: ProfileRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val protectorLock = Any()
    private val json = Json { encodeDefaults = true }

    // Ephemeral 256-bit secrets kept solely in process RAM to block localhost hijacking and port fingerprinting.
    val controllerSecret: String = generateSecretHex()
    val proxySecret: String = generateSecretHex()

    private val _status = MutableStateFlow(CoreStatus())
    val status: StateFlow<CoreStatus> = _status.asStateFlow()

    private val mihomoDir = File(appContext.filesDir, "mihomo")
    private val legacyRuntimeYamlFile = File(mihomoDir, "runtime.yaml")

    @Volatile
    private var coreInitialized = false

    @Volatile
    private var lastTrimElapsedMs = 0L

    private var protectorOwner: Any? = null
    private var protectFdFn: ((Int) -> Boolean)? = null
    private var protectSocketFn: ((Socket) -> Boolean)? = null
    private var networkProviderOwner: Any? = null
    private var physicalNetworkProvider: (() -> Network?)? = null

    private var masterTunPfd: ParcelFileDescriptor? = null
    private var activeKernelParams: KernelTunParams? = null
    private var activeMixedPort: Int = 0
    @Volatile
    private var systemDnsSnapshot: List<String> = emptyList()
    private var onServiceStopRequested: (() -> Unit)? = null
    private var onPreActivate: (suspend (String, Int) -> Unit)? = null

    private val goSocketProtector = SocketProtector { fd ->
        val fn = synchronized(protectorLock) { protectFdFn }
        fn?.invoke(fd.toInt()) ?: true
    }

    fun attachServiceStopHandler(handler: (() -> Unit)?) {
        onServiceStopRequested = handler
    }

    fun attachPreActivateHook(hook: (suspend (profileId: String, controllerPort: Int) -> Unit)?) {
        onPreActivate = hook
    }

    fun attachVpnProtector(
        owner: Any,
        protectFd: (Int) -> Boolean,
        protectSocket: (Socket) -> Boolean
    ) {
        synchronized(protectorLock) {
            protectorOwner = owner
            protectFdFn = protectFd
            protectSocketFn = protectSocket
        }
        Neoclashcore.setSocketProtector(goSocketProtector)
    }

    fun detachVpnProtector(owner: Any) {
        val cleared = synchronized(protectorLock) {
            if (protectorOwner !== owner) return@synchronized false
            protectorOwner = null
            protectFdFn = null
            protectSocketFn = null
            true
        }
        if (cleared && coreInitialized) {
            runCatching { Neoclashcore.setSocketProtector(null) }
        }
    }

    fun attachPhysicalNetworkProvider(owner: Any, provider: () -> Network?) {
        synchronized(protectorLock) {
            networkProviderOwner = owner
            physicalNetworkProvider = provider
        }
    }

    fun detachPhysicalNetworkProvider(owner: Any) {
        synchronized(protectorLock) {
            if (networkProviderOwner === owner) {
                networkProviderOwner = null
                physicalNetworkProvider = null
            }
        }
    }

    fun protectSocket(socket: Socket): Boolean {
        val fn = synchronized(protectorLock) { protectSocketFn } ?: return true
        return fn(socket)
    }

    fun currentPhysicalNetwork(): Network? {
        val provider = synchronized(protectorLock) { physicalNetworkProvider }
        return provider?.invoke()
    }

    fun onPhysicalNetworkChanged(dnsServers: List<String>, isPrivateDnsActive: Boolean) {
        val dnsChanged = dnsServers != systemDnsSnapshot
        systemDnsSnapshot = dnsServers
        _status.update { it.copy(isPrivateDnsActive = isPrivateDnsActive) }
        if (dnsChanged && _status.value.state == VpnState.ACTIVE) {
            scope.launch {
                if (preferences.currentSettings().appendSystemDns) {
                    reload()
                }
            }
        }
    }

    fun validateRawProfileYaml(rawYaml: String) {
        // Skip validation while the core is unloaded so offline imports never wake libgojni.so.
        if (!coreInitialized) return
        val overrideJson = runCatching {
            val cfg = UserSettings().toOverrideConfig(
                controllerPort = 0,
                controllerSecret = "",
                systemDnsServers = systemDnsSnapshot,
                mixedPort = 7890,
                proxySecret = ""
            )
            json.encodeToString(cfg)
        }.getOrDefault("{}")
        Neoclashcore.validateConfigContent(rawYaml, overrideJson)
    }

    suspend fun startInService(
        establishTun: (UserSettings) -> ParcelFileDescriptor,
        onPrepareNetwork: () -> Unit = {},
        onActivated: (UserSettings) -> Unit,
        onFailureCleanup: () -> Unit
    ) = withContext(Dispatchers.IO) {
        val started = mutex.withLock {
            if (_status.value.state == VpnState.ACTIVE || _status.value.state == VpnState.STARTING) {
                return@withLock false
            }
            _status.update { it.copy(state = VpnState.STARTING, lastError = null) }

            var newMasterPfd: ParcelFileDescriptor? = null
            try {
                ensureCoreInitializedLocked()
                // Seed physical network DNS observations before generating overrideJson on cold start.
                onPrepareNetwork()
                val settings = preferences.currentSettings()
                val profile = resolveActiveProfile(settings)
                    ?: error("请先添加并选择一个订阅配置")
                val baseYaml = profileRepository.getYamlFile(profile.id)
                require(baseYaml.exists() && baseYaml.length() > 0) { "订阅配置文件不存在或为空" }

                val nextMixedPort = allocateLoopbackPort()
                val overrideJson = buildOverrideJson(settings, reuseActivePort = false, mixedPort = nextMixedPort)
                val stageId = Neoclashcore.stageConfig(baseYaml.absolutePath, overrideJson)

                newMasterPfd = establishTun(settings)
                val childFd = ParcelFileDescriptor.dup(newMasterPfd.fileDescriptor).detachFd()
                val boundPort = Neoclashcore.applyStagedTunConfig(stageId, childFd.toLong()).toInt()
                val actualMixedPort = Neoclashcore.getActiveMixedPort().toInt().takeIf { it > 0 } ?: nextMixedPort

                masterTunPfd = newMasterPfd
                activeMixedPort = actualMixedPort
                activeKernelParams = settings.toKernelTunParams()
                onActivated(settings)

                // Replay pending offline selections and close stale early sockets before publishing ACTIVE.
                runCatching { onPreActivate?.invoke(profile.id, boundPort) }

                _status.value = CoreStatus(
                    state = VpnState.ACTIVE,
                    controllerPort = boundPort,
                    mixedPort = actualMixedPort,
                    activeProfileId = profile.id,
                    activeProfileName = profile.name,
                    connectedSinceEpochMs = System.currentTimeMillis(),
                    isPrivateDnsActive = _status.value.isPrivateDnsActive,
                    lastError = null
                )
                true
            } catch (t: Throwable) {
                val safeMsg = sanitizeLogMessage(t.message ?: t.javaClass.simpleName)
                Log.e("NeoClash", "Core startInService failed: $safeMsg")
                runCatching { newMasterPfd?.close() }
                runCatching { Neoclashcore.suspendCore() }
                runCatching { legacyRuntimeYamlFile.delete() }
                masterTunPfd = null
                activeMixedPort = 0
                activeKernelParams = null
                onFailureCleanup()
                _status.value = CoreStatus(
                    state = VpnState.STOPPED,
                    lastError = safeMsg
                )
                false
            }
        }

        if (started) {
            maybeBackgroundRefreshStaleProfile()
        }
    }

    suspend fun reload(
        establishTun: ((UserSettings) -> ParcelFileDescriptor)? = null,
        onTunRebuilt: ((UserSettings) -> Unit)? = null
    ): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _status.value
            if (current.state != VpnState.ACTIVE) return@withLock
            val currentMaster = masterTunPfd ?: return@withLock
            var kernelMasterReplaced = false
            var newMaster: ParcelFileDescriptor? = null

            try {
                val settings = preferences.currentSettings()
                val profile = resolveActiveProfile(settings)
                    ?: error("当前无可用订阅配置")
                val baseYaml = profileRepository.getYamlFile(profile.id)
                require(baseYaml.exists()) { "订阅文件不存在" }

                val targetMixedPort = if (activeMixedPort > 0) activeMixedPort else allocateLoopbackPort()
                val overrideJson = buildOverrideJson(settings, reuseActivePort = true, mixedPort = targetMixedPort)
                val stageId = Neoclashcore.stageConfig(baseYaml.absolutePath, overrideJson)

                val nextKernel = settings.toKernelTunParams()
                val kernelChanged = nextKernel != activeKernelParams

                val boundPort = if (kernelChanged && establishTun != null) {
                    newMaster = establishTun(settings)
                    // Once establish() succeeds, Android netd detaches the previous TUN interface immediately.
                    kernelMasterReplaced = true
                    val childFd = ParcelFileDescriptor.dup(newMaster.fileDescriptor).detachFd()
                    val port = Neoclashcore.applyStagedTunConfig(stageId, childFd.toLong()).toInt()
                    runCatching { currentMaster.close() }
                    masterTunPfd = newMaster
                    activeKernelParams = nextKernel
                    onTunRebuilt?.invoke(settings)
                    port
                } else {
                    // Kernel TUN parameters unchanged: mint a fresh child FD from the existing masterPfd
                    // so mihomo can replace its listener without dropping tun0 or recreating VpnService.
                    val childFd = ParcelFileDescriptor.dup(currentMaster.fileDescriptor).detachFd()
                    Neoclashcore.applyStagedTunConfig(stageId, childFd.toLong()).toInt()
                }

                val actualMixedPort = Neoclashcore.getActiveMixedPort().toInt().takeIf { it > 0 } ?: targetMixedPort
                activeMixedPort = actualMixedPort

                runCatching { onPreActivate?.invoke(profile.id, boundPort) }

                _status.update {
                    it.copy(
                        controllerPort = boundPort,
                        mixedPort = actualMixedPort,
                        activeProfileId = profile.id,
                        activeProfileName = profile.name,
                        lastError = null
                    )
                }
            } catch (t: Throwable) {
                val safeMsg = sanitizeLogMessage(t.message ?: t.javaClass.simpleName)
                Log.e("NeoClash", "Core reload failed: $safeMsg")
                if (kernelMasterReplaced) {
                    runCatching { newMaster?.close() }
                    runCatching { currentMaster.close() }
                    runCatching { Neoclashcore.suspendCore() }
                    masterTunPfd = null
                    activeMixedPort = 0
                    activeKernelParams = null
                    onServiceStopRequested?.invoke()
                    _status.value = CoreStatus(state = VpnState.STOPPED, lastError = "重建隧道失败: $safeMsg")
                } else {
                    _status.update { it.copy(lastError = "热重载失败: $safeMsg") }
                }
            }
        }
    }

    // Mode switching performs a zero-drop reload so DNS nameserver and policy stay aligned with the new mode.
    suspend fun switchMode(mode: ProxyMode) {
        preferences.setProxyMode(mode)
        if (_status.value.state == VpnState.ACTIVE) {
            reload()
        }
    }

    suspend fun closeStaleGroupConnections(groupName: String, targetName: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (_status.value.state != VpnState.ACTIVE) return@withLock
            Neoclashcore.closeStaleGroupConnections(groupName, targetName)
        }
    }

    // Safe to call from any state; short-circuits as No-op if already STOPPED or STOPPING.
    fun requestStop() {
        val st = _status.value.state
        if (st == VpnState.STOPPED || st == VpnState.STOPPING) return
        scope.launch { stopAndTeardown() }
    }

    suspend fun stopAndTeardown() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val st = _status.value.state
            if (st == VpnState.STOPPED || st == VpnState.STOPPING) return@withLock
            _status.update { it.copy(state = VpnState.STOPPING) }

            runCatching { Neoclashcore.suspendCore() }
            runCatching { masterTunPfd?.close() }
            runCatching { legacyRuntimeYamlFile.delete() }
            masterTunPfd = null
            activeMixedPort = 0
            activeKernelParams = null
            onServiceStopRequested?.invoke()

            _status.value = CoreStatus(state = VpnState.STOPPED)
        }
    }

    /**
     * Releases Go heap pages only if initialized, debounced to prevent back-to-back STW GC spikes.
     */
    fun trimMemoryIfInitialized() {
        if (!coreInitialized) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTrimElapsedMs < TRIM_DEBOUNCE_MS) return
        lastTrimElapsedMs = now
        runCatching { Neoclashcore.freeMemory() }
    }

    private fun ensureCoreInitializedLocked() {
        if (coreInitialized) return
        mihomoDir.mkdirs()
        runCatching { legacyRuntimeYamlFile.delete() }
        ensureCountryMmdbPresent()
        Neoclashcore.initCore(mihomoDir.absolutePath, 180L)
        if (synchronized(protectorLock) { protectFdFn != null }) {
            Neoclashcore.setSocketProtector(goSocketProtector)
        }
        coreInitialized = true
    }

    // Copies the ~280KB Country-only-cn-private.mmdb out of APK assets without buffering the whole
    // file into the Java heap on every cold start.
    private fun ensureCountryMmdbPresent() {
        val target = File(mihomoDir, "Country.mmdb")
        val assetLength = runCatching {
            appContext.assets.openFd("Country.mmdb").use { it.length }
        }.getOrNull()
        val alreadyPresent = if (assetLength != null && assetLength > 0L) {
            target.exists() && target.length() == assetLength
        } else {
            target.exists() && target.length() > 1024L
        }
        if (alreadyPresent) return

        val tmp = File(mihomoDir, "Country.mmdb.tmp")
        appContext.assets.open("Country.mmdb").use { input ->
            tmp.outputStream().use { output ->
                input.copyTo(output, bufferSize = 8192)
            }
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private suspend fun resolveActiveProfile(settings: UserSettings) =
        profileRepository.getProfile(settings.activeProfileId)
            ?: profileRepository.profiles.value.firstOrNull()?.also { fallback ->
                preferences.setActiveProfileId(fallback.id)
            }

    private fun buildOverrideJson(settings: UserSettings, reuseActivePort: Boolean, mixedPort: Int): String {
        val port = if (reuseActivePort) _status.value.controllerPort else 0
        val cfg = settings.toOverrideConfig(
            controllerPort = port,
            controllerSecret = controllerSecret,
            systemDnsServers = systemDnsSnapshot,
            mixedPort = mixedPort,
            proxySecret = proxySecret
        )
        return json.encodeToString(cfg)
    }

    private fun allocateLoopbackPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun maybeBackgroundRefreshStaleProfile() {
        scope.launch {
            val settings = preferences.currentSettings()
            if (!settings.autoUpdateOnConnect) return@launch
            val profile = resolveActiveProfile(settings) ?: return@launch
            // Never fall back to physical-network direct fetch silently on background updates
            // so a rogue base station blocking proxy nodes cannot elicit plaintext DNS/SNI leaks.
            val updated = runCatching {
                profileRepository.updateIfStale(
                    profileId = profile.id,
                    useLocalProxy = true,
                    mixedPort = _status.value.mixedPort,
                    proxySecret = proxySecret,
                    allowDirectFallback = false
                )
            }.getOrDefault(false)
            if (updated) {
                reload()
            }
        }
    }

    private fun generateSecretHex(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TRIM_DEBOUNCE_MS = 3000L
        private val urlTokenPattern = Regex("""(https?://[^/\s"']+)[^\s"']*""")

        fun sanitizeLogMessage(message: String?): String {
            if (message.isNullOrBlank()) return ""
            return urlTokenPattern.replace(message) { match -> "${match.groupValues[1]}/•••" }
        }
    }
}
