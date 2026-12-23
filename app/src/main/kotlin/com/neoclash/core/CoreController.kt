package com.neoclash.core

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import com.neoclash.data.AppPreferences
import com.neoclash.data.KernelTunParams
import com.neoclash.data.ProfileRepository
import com.neoclash.data.ProxyMode
import com.neoclash.data.UserSettings
import com.neoclash.go.neoclashcore.Neoclashcore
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
    private val json = Json { encodeDefaults = true }

    // Ephemeral 256-bit secrets kept solely in process RAM to block localhost hijacking and port fingerprinting.
    val controllerSecret: String = generateSecretHex()
    val proxySecret: String = generateSecretHex()

    private val _status = MutableStateFlow(CoreStatus())
    val status: StateFlow<CoreStatus> = _status.asStateFlow()

    private val mihomoDir = File(appContext.filesDir, "mihomo")
    private val runtimeYamlFile = File(mihomoDir, "runtime.yaml")

    @Volatile
    private var coreInitialized = false

    private var masterTunPfd: ParcelFileDescriptor? = null
    private var activeKernelParams: KernelTunParams? = null
    private var activeMixedPort: Int = 0
    private var systemDnsSnapshot: List<String> = emptyList()
    private var onServiceStopRequested: (() -> Unit)? = null
    private var onCoreActivated: (suspend (String) -> Unit)? = null

    fun attachServiceStopHandler(handler: (() -> Unit)?) {
        onServiceStopRequested = handler
    }

    fun attachPostStartHook(hook: (suspend (String) -> Unit)?) {
        onCoreActivated = hook
    }

    fun updateNetworkObservations(dnsServers: List<String>, isPrivateDnsActive: Boolean) {
        systemDnsSnapshot = dnsServers
        _status.update { it.copy(isPrivateDnsActive = isPrivateDnsActive) }
    }

    suspend fun startInService(
        establishTun: (UserSettings) -> ParcelFileDescriptor,
        onPrepareNetwork: () -> Unit = {},
        onActivated: (UserSettings) -> Unit,
        onFailureCleanup: () -> Unit
    ) = withContext(Dispatchers.IO) {
        val startedProfileId = mutex.withLock {
            if (_status.value.state == VpnState.ACTIVE || _status.value.state == VpnState.STARTING) {
                return@withLock null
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
                Neoclashcore.buildConfig(
                    baseYaml.absolutePath,
                    runtimeYamlFile.absolutePath,
                    overrideJson
                )

                newMasterPfd = establishTun(settings)
                val childFd = ParcelFileDescriptor.dup(newMasterPfd.fileDescriptor).detachFd()
                val boundPort = Neoclashcore.applyTunConfig(
                    runtimeYamlFile.absolutePath,
                    childFd.toLong()
                ).toInt()

                masterTunPfd = newMasterPfd
                activeMixedPort = nextMixedPort
                activeKernelParams = settings.toKernelTunParams()
                onActivated(settings)

                _status.value = CoreStatus(
                    state = VpnState.ACTIVE,
                    controllerPort = boundPort,
                    mixedPort = nextMixedPort,
                    activeProfileId = profile.id,
                    activeProfileName = profile.name,
                    connectedSinceEpochMs = System.currentTimeMillis(),
                    isPrivateDnsActive = _status.value.isPrivateDnsActive,
                    lastError = null
                )
                profile.id
            } catch (t: Throwable) {
                val safeMsg = sanitizeLogMessage(t.message ?: t.javaClass.simpleName)
                Log.e("NeoClash", "Core startInService failed: $safeMsg")
                runCatching { newMasterPfd?.close() }
                runCatching { Neoclashcore.suspendCore() }
                runCatching { runtimeYamlFile.delete() }
                masterTunPfd = null
                activeMixedPort = 0
                activeKernelParams = null
                onFailureCleanup()
                _status.value = CoreStatus(
                    state = VpnState.STOPPED,
                    lastError = safeMsg
                )
                null
            }
        }

        if (startedProfileId != null) {
            runCatching { onCoreActivated?.invoke(startedProfileId) }
            maybeBackgroundRefreshStaleProfile()
        }
    }

    suspend fun reload(
        establishTun: ((UserSettings) -> ParcelFileDescriptor)? = null,
        onTunRebuilt: ((UserSettings) -> Unit)? = null
    ): Unit = withContext(Dispatchers.IO) {
        val reloadedProfileId = mutex.withLock {
            val current = _status.value
            if (current.state != VpnState.ACTIVE) return@withLock null
            val currentMaster = masterTunPfd ?: return@withLock null

            try {
                val settings = preferences.currentSettings()
                val profile = resolveActiveProfile(settings)
                    ?: error("当前无可用订阅配置")
                val baseYaml = profileRepository.getYamlFile(profile.id)
                require(baseYaml.exists()) { "订阅文件不存在" }

                val targetMixedPort = if (activeMixedPort > 0) activeMixedPort else allocateLoopbackPort()
                val overrideJson = buildOverrideJson(settings, reuseActivePort = true, mixedPort = targetMixedPort)
                Neoclashcore.buildConfig(
                    baseYaml.absolutePath,
                    runtimeYamlFile.absolutePath,
                    overrideJson
                )

                val nextKernel = settings.toKernelTunParams()
                val kernelChanged = nextKernel != activeKernelParams

                val boundPort = if (kernelChanged && establishTun != null) {
                    val newMaster = establishTun(settings)
                    try {
                        val childFd = ParcelFileDescriptor.dup(newMaster.fileDescriptor).detachFd()
                        val port = Neoclashcore.applyTunConfig(
                            runtimeYamlFile.absolutePath,
                            childFd.toLong()
                        ).toInt()
                        runCatching { currentMaster.close() }
                        masterTunPfd = newMaster
                        activeKernelParams = nextKernel
                        onTunRebuilt?.invoke(settings)
                        port
                    } catch (t: Throwable) {
                        runCatching { newMaster.close() }
                        throw t
                    }
                } else {
                    // Kernel TUN parameters unchanged: mint a fresh child FD from the existing masterPfd
                    // so mihomo can replace its listener without dropping tun0 or recreating VpnService.
                    val childFd = ParcelFileDescriptor.dup(currentMaster.fileDescriptor).detachFd()
                    Neoclashcore.applyTunConfig(
                        runtimeYamlFile.absolutePath,
                        childFd.toLong()
                    ).toInt()
                }

                activeMixedPort = targetMixedPort
                _status.update {
                    it.copy(
                        controllerPort = boundPort,
                        mixedPort = targetMixedPort,
                        activeProfileId = profile.id,
                        activeProfileName = profile.name,
                        lastError = null
                    )
                }
                profile.id
            } catch (t: Throwable) {
                val safeMsg = sanitizeLogMessage(t.message ?: t.javaClass.simpleName)
                Log.e("NeoClash", "Core reload failed: $safeMsg")
                _status.update { it.copy(lastError = "热重载失败: $safeMsg") }
                null
            }
        }
        if (reloadedProfileId != null) {
            runCatching { onCoreActivated?.invoke(reloadedProfileId) }
        }
    }

    // Switch mode via Go instead of PATCH /configs because mihomo enables embedMode on Android (HTTP 405).
    suspend fun switchMode(mode: ProxyMode) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (_status.value.state != VpnState.ACTIVE) return@withLock
            Neoclashcore.setMode(mode.wireValue)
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
            runCatching { runtimeYamlFile.delete() }
            masterTunPfd = null
            activeMixedPort = 0
            activeKernelParams = null
            onServiceStopRequested?.invoke()

            _status.value = CoreStatus(state = VpnState.STOPPED)
        }
    }

    /**
     * Releases Go heap pages only if the core has already been initialized, preventing memory-pressure
     * callbacks while STOPPED from lazily loading libgojni.so into RAM.
     */
    fun trimMemoryIfInitialized() {
        if (!coreInitialized) return
        runCatching { Neoclashcore.freeMemory() }
    }

    private fun ensureCoreInitializedLocked() {
        if (coreInitialized) return
        mihomoDir.mkdirs()
        ensureCountryMmdbPresent()
        Neoclashcore.initCore(mihomoDir.absolutePath, 180L)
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
            val updated = runCatching {
                profileRepository.updateIfStale(
                    profileId = profile.id,
                    useLocalProxy = true,
                    mixedPort = _status.value.mixedPort,
                    proxySecret = proxySecret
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
        private val urlTokenPattern = Regex("""(https?://[^/\s"']+)[^\s"']*""")

        fun sanitizeLogMessage(message: String?): String {
            if (message.isNullOrBlank()) return ""
            return urlTokenPattern.replace(message) { match -> "${match.groupValues[1]}/•••" }
        }
    }
}
