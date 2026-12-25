package com.neoclash.data

import android.content.Context
import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

class ProxyFetchFailedException(message: String, cause: Throwable? = null) : IOException(message, cause)

class ProfileRepository(
    private val context: Context,
    baseHttpClient: OkHttpClient? = null,
    private val directSocketProtector: ((Socket) -> Boolean)? = null,
    private val physicalNetworkProvider: (() -> Network?)? = null,
    private val coreValidator: ((String) -> Unit)? = null
) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }
    private val profilesDir = File(context.filesDir, "profiles")
    private val indexFile = File(profilesDir, "index.json")
    private val ioMutex = Mutex()

    private val directClient = (baseHttpClient?.newBuilder() ?: OkHttpClient.Builder())
        .proxy(Proxy.NO_PROXY)
        .followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _profiles = MutableStateFlow(loadProfilesFromDisk())
    val profiles: StateFlow<List<SubscriptionProfile>> = _profiles.asStateFlow()

    fun getYamlFile(profileId: String): File = File(profilesDir, "$profileId.yaml")

    fun getProfile(profileId: String?): SubscriptionProfile? {
        if (profileId.isNullOrBlank()) return null
        return _profiles.value.firstOrNull { it.id == profileId }
    }

    suspend fun resolveInsecureNodeCount(profile: SubscriptionProfile): Int {
        if (profile.insecureNodeCount >= 0) return profile.insecureNodeCount
        return withContext(Dispatchers.IO) {
            val computed = countInsecureTlsNodesInFile(getYamlFile(profile.id))
            ioMutex.withLock {
                val currentList = _profiles.value
                val idx = currentList.indexOfFirst { it.id == profile.id }
                if (idx >= 0 && currentList[idx].insecureNodeCount != computed) {
                    val updated = currentList.toMutableList()
                    updated[idx] = updated[idx].copy(insecureNodeCount = computed)
                    saveIndexLocked(updated)
                    _profiles.value = updated
                }
            }
            computed
        }
    }

    suspend fun fetchAndSaveProfile(
        name: String,
        url: String,
        existingId: String? = null,
        useLocalProxy: Boolean = false,
        mixedPort: Int = 0,
        proxySecret: String = "",
        allowDirectFallback: Boolean = false
    ): SubscriptionProfile = withContext(Dispatchers.IO) {
        val trimmedUrl = url.trim()
        requireHttpsUrl(trimmedUrl)

        val (body, userInfo) = downloadWithFallback(
            url = trimmedUrl,
            useLocalProxy = useLocalProxy,
            mixedPort = mixedPort,
            proxySecret = proxySecret,
            allowDirectFallback = allowDirectFallback
        )
        validateClashYaml(body)
        coreValidator?.invoke(body)
        val insecureCount = countInsecureTlsNodes(body)
        val id = existingId ?: UUID.randomUUID().toString()
        val profile = SubscriptionProfile(
            id = id,
            name = name.trim().ifEmpty { "订阅 ${(_profiles.value.size + 1)}" },
            url = trimmedUrl,
            updatedAtEpochMs = System.currentTimeMillis(),
            userInfo = userInfo,
            insecureNodeCount = insecureCount
        )

        ioMutex.withLock {
            profilesDir.mkdirs()
            atomicWriteText(getYamlFile(id), body)
            val nextList = _profiles.value
                .filterNot { it.id == id }
                .plus(profile)
            saveIndexLocked(nextList)
            _profiles.value = nextList
        }
        profile
    }

    suspend fun importRawYaml(name: String, yamlContent: String): SubscriptionProfile =
        withContext(Dispatchers.IO) {
            validateClashYaml(yamlContent)
            coreValidator?.invoke(yamlContent)
            val insecureCount = countInsecureTlsNodes(yamlContent)
            val id = UUID.randomUUID().toString()
            val profile = SubscriptionProfile(
                id = id,
                name = name.trim().ifEmpty { "本地配置" },
                url = "",
                updatedAtEpochMs = System.currentTimeMillis(),
                userInfo = null,
                insecureNodeCount = insecureCount
            )
            ioMutex.withLock {
                profilesDir.mkdirs()
                atomicWriteText(getYamlFile(id), yamlContent)
                val nextList = _profiles.value + profile
                saveIndexLocked(nextList)
                _profiles.value = nextList
            }
            profile
        }

    suspend fun deleteProfile(id: String) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            getYamlFile(id).delete()
            val nextList = _profiles.value.filterNot { it.id == id }
            saveIndexLocked(nextList)
            _profiles.value = nextList
        }
    }

    suspend fun updateIfStale(
        profileId: String,
        maxAgeMs: Long = 24L * 60 * 60 * 1000,
        useLocalProxy: Boolean,
        mixedPort: Int,
        proxySecret: String = "",
        allowDirectFallback: Boolean = false
    ): Boolean {
        val current = getProfile(profileId) ?: return false
        if (current.url.isBlank()) return false
        if (System.currentTimeMillis() - current.updatedAtEpochMs < maxAgeMs) return false
        fetchAndSaveProfile(
            name = current.name,
            url = current.url,
            existingId = current.id,
            useLocalProxy = useLocalProxy,
            mixedPort = mixedPort,
            proxySecret = proxySecret,
            allowDirectFallback = allowDirectFallback
        )
        return true
    }

    // Try authenticated local proxy first when VPN is active; only hit the physical network
    // directly when the caller explicitly consents, preventing rogue base stations from probing SNI/DNS.
    private fun downloadWithFallback(
        url: String,
        useLocalProxy: Boolean,
        mixedPort: Int,
        proxySecret: String,
        allowDirectFallback: Boolean
    ): Pair<String, SubscriptionUserInfo?> {
        if (useLocalProxy && mixedPort > 0) {
            val builder = directClient.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", mixedPort)))
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
            if (proxySecret.isNotBlank()) {
                val credential = Credentials.basic("neoclash", proxySecret)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) return@proxyAuthenticator null
                    response.request.newBuilder()
                        .header("Proxy-Authorization", credential)
                        .build()
                }
            }
            val proxiedClient = builder.build()
            val proxyResult = runCatching { executeFetch(proxiedClient, url) }
            proxyResult.onSuccess { return it }
            if (!allowDirectFallback) {
                throw ProxyFetchFailedException(
                    "通过代理通道拉取订阅失败（已拦截物理网直连回退以防基站嗅探订阅域名）",
                    proxyResult.exceptionOrNull()
                )
            }
            return executeFetch(buildProtectedDirectClient(), url)
        }
        return executeFetch(directClient, url)
    }

    private fun buildProtectedDirectClient(): OkHttpClient {
        val protector = directSocketProtector
        val networkProvider = physicalNetworkProvider
        if (protector == null && networkProvider == null) return directClient

        val builder = directClient.newBuilder()
        if (protector != null) {
            builder.socketFactory(ProtectedSocketFactory(protector))
        }
        if (networkProvider != null) {
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val net = networkProvider()
                    return if (net != null) {
                        net.getAllByName(hostname).toList()
                    } else {
                        Dns.SYSTEM.lookup(hostname)
                    }
                }
            })
        }
        return builder.build()
    }

    private class ProtectedSocketFactory(
        private val protectSocket: (Socket) -> Boolean
    ) : SocketFactory() {
        private fun createProtected(): Socket {
            val socket = Socket()
            // Android libcore allocates the OS descriptor lazily; bind(null) before protect() so VpnService accepts it.
            socket.bind(null)
            if (!protectSocket(socket)) {
                runCatching { socket.close() }
                throw IOException("无法保护直连订阅 Socket（VpnService.protect 返回失败）")
            }
            return socket
        }

        override fun createSocket(): Socket = createProtected()

        override fun createSocket(host: String, port: Int): Socket {
            val socket = createProtected()
            socket.connect(InetSocketAddress(host, port))
            return socket
        }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
            val socket = Socket()
            socket.bind(InetSocketAddress(localHost, localPort))
            if (!protectSocket(socket)) {
                runCatching { socket.close() }
                throw IOException("无法保护直连订阅 Socket（VpnService.protect 返回失败）")
            }
            socket.connect(InetSocketAddress(host, port))
            return socket
        }

        override fun createSocket(host: InetAddress, port: Int): Socket {
            val socket = createProtected()
            socket.connect(InetSocketAddress(host, port))
            return socket
        }

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
            val socket = Socket()
            socket.bind(InetSocketAddress(localAddress, localPort))
            if (!protectSocket(socket)) {
                runCatching { socket.close() }
                throw IOException("无法保护直连订阅 Socket（VpnService.protect 返回失败）")
            }
            socket.connect(InetSocketAddress(address, port))
            return socket
        }
    }

    private fun executeFetch(client: OkHttpClient, url: String): Pair<String, SubscriptionUserInfo?> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "clash.meta")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.request.isHttps) {
                throw IOException("已拦截不安全的 HTTP 明文重定向")
            }
            if (!resp.isSuccessful) {
                throw IOException("订阅请求失败: HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) {
                throw IOException("订阅响应内容为空")
            }
            val userInfo = SubscriptionUserInfo.parse(resp.header("Subscription-Userinfo"))
            return body to userInfo
        }
    }

    private fun loadProfilesFromDisk(): List<SubscriptionProfile> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<SubscriptionProfile>>(indexFile.readText())
        }.getOrDefault(emptyList())
    }

    private fun saveIndexLocked(list: List<SubscriptionProfile>) {
        atomicWriteText(indexFile, json.encodeToString(list))
    }

    private fun atomicWriteText(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }

    companion object {
        private val validTopLevelKeys = listOf("proxies:", "proxy-providers:", "proxy-groups:", "rules:")
        private val validJsonKeys = listOf("\"proxies\"", "\"proxy-providers\"", "\"proxy-groups\"", "\"rules\"")
        private val insecureTlsPattern = Regex(
            """(?:^|[\s{,])["']?skip-cert-verify["']?\s*:\s*["']?true["']?(?=\s|$|[,}#])""",
            RegexOption.IGNORE_CASE
        )

        // Detect self-signed/spoofed-SNI nodes statically so UI can warn without running background log watchers.
        fun countInsecureTlsNodes(yaml: String): Int =
            yaml.lineSequence().sumOf(::countInsecureTlsNodesInLine)

        fun countInsecureTlsNodesInFile(file: File): Int {
            if (!file.exists()) return 0
            return runCatching {
                file.bufferedReader().useLines { lines ->
                    lines.sumOf(::countInsecureTlsNodesInLine)
                }
            }.getOrDefault(0)
        }

        private fun countInsecureTlsNodesInLine(line: String): Int {
            val trimmed = line.trimStart()
            return if (trimmed.startsWith("#")) 0 else insecureTlsPattern.findAll(trimmed).count()
        }

        fun requireHttpsUrl(rawUrl: String) {
            require(rawUrl.trim().startsWith("https://", ignoreCase = true)) {
                "出于安全考虑，仅支持 https:// 加密订阅链接"
            }
        }

        // Mask subscription path/query tokens before rendering in UI so accessibility readers/screenshots cannot leak them.
        fun maskSubscriptionUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return "本地 YAML 导入"
            val schemeIdx = trimmed.indexOf("://")
            if (schemeIdx < 0) return "•••"
            val pathStart = trimmed.indexOfAny(charArrayOf('/', '?', '#'), schemeIdx + 3)
            return if (pathStart < 0) trimmed else "${trimmed.substring(0, pathStart)}/•••"
        }

        // Reject HTTP 200 HTML/captive-portal error bodies before overwriting a working local profile.
        fun validateClashYaml(raw: String) {
            val trimmed = raw.trimStart('\uFEFF').trim()
            require(trimmed.isNotEmpty()) { "订阅内容为空" }
            val headLower = trimmed.take(64).lowercase()
            require(!headLower.startsWith("<!doctype") && !headLower.startsWith("<html")) {
                "响应内容是网页而非 Clash YAML 配置"
            }
            val isJsonClash = trimmed.startsWith("{") && validJsonKeys.any { key ->
                Regex("""${Regex.escape(key)}\s*:""").containsMatchIn(trimmed)
            }
            val isYamlClash = trimmed.lineSequence().any { line ->
                if (line.startsWith(' ') || line.startsWith('\t')) return@any false
                if (line.isBlank() || line.startsWith('#')) return@any false
                validTopLevelKeys.any { key -> line.startsWith(key) }
            }
            require(isJsonClash || isYamlClash) {
                "订阅内容缺少 Clash 配置段（proxies / proxy-groups / rules）"
            }
        }
    }
}
