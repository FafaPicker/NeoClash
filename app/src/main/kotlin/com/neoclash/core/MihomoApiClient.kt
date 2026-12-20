package com.neoclash.core

import com.neoclash.data.ProxyMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

@Serializable
data class ProxyNodeInfo(
    val name: String,
    val type: String,
    val delayMs: Int
)

@Serializable
data class ProxyGroupInfo(
    val name: String,
    val type: String,
    val now: String,
    val all: List<String>,
    val isSelectable: Boolean
)

@Serializable
data class ProxiesSnapshot(
    val groups: List<ProxyGroupInfo>,
    val nodesByName: Map<String, ProxyNodeInfo>
)

data class TrafficSample(
    val upBps: Long,
    val downBps: Long,
    val upTotalBytes: Long,
    val downTotalBytes: Long
)

data class ConnectionItem(
    val id: String,
    val host: String,
    val destinationPort: String,
    val network: String,
    val inboundType: String,
    val rule: String,
    val rulePayload: String,
    val chainText: String,
    val uploadBytes: Long,
    val downloadBytes: Long,
    val startIso: String
)

data class ConnectionsSnapshot(
    val uploadTotal: Long,
    val downloadTotal: Long,
    val connections: List<ConnectionItem>
)

data class LogEntry(
    val id: Long,
    val level: String,
    val payload: String
)

/**
 * Fixed-capacity ring buffer preventing unbounded heap growth when Monitor Logs stays open.
 */
class LogRingBuffer(private val maxSize: Int = 500) {
    private val entries = ArrayDeque<LogEntry>(maxSize)
    private var nextId = 1L

    @Synchronized
    fun append(level: String, payload: String): LogEntry {
        if (entries.size >= maxSize) {
            entries.removeFirst()
        }
        val entry = LogEntry(id = nextId++, level = level, payload = payload)
        entries.addLast(entry)
        return entry
    }

    @Synchronized
    fun appendBatch(items: List<Pair<String, String>>) {
        for ((level, payload) in items) {
            if (entries.size >= maxSize) {
                entries.removeFirst()
            }
            entries.addLast(LogEntry(id = nextId++, level = level, payload = payload))
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun snapshot(): List<LogEntry> = entries.toList()
}

class MihomoApiClient(
    private val portProvider: () -> Int,
    private val secret: String,
    baseHttpClient: OkHttpClient? = null
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client = (baseHttpClient?.newBuilder() ?: OkHttpClient.Builder())
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    suspend fun switchMode(mode: ProxyMode) = withContext(Dispatchers.IO) {
        val port = requireActivePort()
        val body = """{"mode":"${mode.wireValue}"}""".toRequestBody(jsonMediaType)
        val req = requestBuilder(port, "configs").patch(body).build()
        executeExpectSuccess(req)
    }

    suspend fun fetchVersion(): String = withContext(Dispatchers.IO) {
        val port = requireActivePort()
        val req = requestBuilder(port, "version").get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("GET /version failed: ${resp.code}")
            resp.body?.string().orEmpty()
        }
    }

    suspend fun fetchProxies(includeGlobal: Boolean = false): ProxiesSnapshot =
        withContext(Dispatchers.IO) {
            val port = requireActivePort()
            val req = requestBuilder(port, "proxies").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("GET /proxies failed: HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty()
                parseProxiesSnapshot(raw, includeGlobal = includeGlobal)
            }
        }

    suspend fun selectProxy(groupName: String, nodeName: String) = withContext(Dispatchers.IO) {
        val port = requireActivePort()
        val payload = """{"name":${jsonCodec.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(nodeName))}}"""
        val url = baseUrlBuilder(port)
            .addPathSegment("proxies")
            .addPathSegment(groupName)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $secret")
            .put(payload.toRequestBody(jsonMediaType))
            .build()
        executeExpectSuccess(req)
    }

    suspend fun testGroupDelay(
        groupName: String,
        testUrl: String = DEFAULT_TEST_URL,
        timeoutMs: Int = 5000
    ): Map<String, Int> = withContext(Dispatchers.IO) {
        val port = requireActivePort()
        val url = baseUrlBuilder(port)
            .addPathSegment("group")
            .addPathSegment(groupName)
            .addPathSegment("delay")
            .addQueryParameter("url", testUrl)
            .addQueryParameter("timeout", timeoutMs.toString())
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $secret")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            // mihomo returns HTTP 504 when every node in the group timed out.
            if (resp.code == 504) return@withContext emptyMap()
            if (!resp.isSuccessful) {
                throw IOException("GET /group/$groupName/delay failed: HTTP ${resp.code}")
            }
            val raw = resp.body?.string().orEmpty()
            parseDelayMap(raw)
        }
    }

    suspend fun closeConnection(id: String) = withContext(Dispatchers.IO) {
        val port = requireActivePort()
        val url = baseUrlBuilder(port)
            .addPathSegment("connections")
            .addPathSegment(id)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $secret")
            .delete()
            .build()
        executeExpectSuccess(req)
    }

    suspend fun closeAllConnections() = withContext(Dispatchers.IO) {
        val port = requireActivePort()
        val req = requestBuilder(port, "connections").delete().build()
        executeExpectSuccess(req)
    }

    fun trafficFlow(): Flow<String> = webSocketTextFlow("/traffic")

    fun connectionsFlow(intervalMs: Int = 1000): Flow<String> =
        webSocketTextFlow("/connections?interval=$intervalMs")

    fun logsFlow(level: String = "info"): Flow<String> =
        webSocketTextFlow("/logs?level=$level")

    private fun webSocketTextFlow(path: String): Flow<String> = callbackFlow {
        val port = portProvider()
        if (port <= 0) {
            close()
            return@callbackFlow
        }
        val req = Request.Builder()
            .url("ws://127.0.0.1:$port$path")
            .header("Authorization", "Bearer $secret")
            .build()
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                trySend(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close()
            }
        })
        awaitClose { ws.close(1000, "lifecycle stopped") }
    }

    private fun executeExpectSuccess(req: Request) {
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("${req.method} ${req.url.encodedPath} failed: HTTP ${resp.code}")
            }
        }
    }

    private fun baseUrlBuilder(port: Int): HttpUrl.Builder =
        HttpUrl.Builder()
            .scheme("http")
            .host("127.0.0.1")
            .port(port)

    private fun requestBuilder(port: Int, vararg segments: String): Request.Builder {
        val urlBuilder = baseUrlBuilder(port)
        for (segment in segments) {
            urlBuilder.addPathSegment(segment)
        }
        return Request.Builder()
            .url(urlBuilder.build())
            .header("Authorization", "Bearer $secret")
    }

    private fun requireActivePort(): Int {
        val port = portProvider()
        check(port > 0) { "mihomo 控制面未启动" }
        return port
    }

    companion object {
        const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
        @OptIn(ExperimentalSerializationApi::class)
        private val jsonCodec = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }
        private val groupTypes = setOf("Selector", "URLTest", "Fallback", "LoadBalance")

        // Lean DTOs skip unused mihomo fields during streaming decode instead of building full JSON DOM trees.
        @Serializable
        private data class ProxyHistoryDto(val delay: Int = 0)

        @Serializable
        private data class ProxyEntryDto(
            val type: String = "",
            val now: String = "",
            val all: List<String> = emptyList(),
            val hidden: Boolean = false,
            val history: List<ProxyHistoryDto> = emptyList()
        )

        @Serializable
        private data class ProxiesResponseDto(val proxies: Map<String, ProxyEntryDto> = emptyMap())

        @Serializable
        private data class TrafficDto(
            val up: Long = 0L,
            val down: Long = 0L,
            val upTotal: Long = 0L,
            val downTotal: Long = 0L
        )

        @Serializable
        private data class ConnectionMetaDto(
            val network: String = "",
            val type: String = "",
            val host: String = "",
            val sniffHost: String = "",
            val destinationIP: String = "",
            val destinationPort: String = ""
        )

        @Serializable
        private data class ConnectionEntryDto(
            val id: String = "",
            val metadata: ConnectionMetaDto? = null,
            val upload: Long = 0L,
            val download: Long = 0L,
            val start: String = "",
            val chains: List<String> = emptyList(),
            val rule: String = "",
            val rulePayload: String = ""
        )

        @Serializable
        private data class ConnectionsResponseDto(
            val uploadTotal: Long = 0L,
            val downloadTotal: Long = 0L,
            val connections: List<ConnectionEntryDto>? = null
        )

        @Serializable
        private data class LogLineDto(
            val type: String = "info",
            val payload: String = ""
        )

        fun parseProxiesSnapshot(rawJson: String, includeGlobal: Boolean = false): ProxiesSnapshot {
            if (rawJson.isBlank()) return ProxiesSnapshot(emptyList(), emptyMap())
            val proxiesMap = jsonCodec.decodeFromString<ProxiesResponseDto>(rawJson).proxies
            if (proxiesMap.isEmpty()) return ProxiesSnapshot(emptyList(), emptyMap())

            val globalOrder = proxiesMap["GLOBAL"]
                ?.all
                ?.withIndex()
                ?.associate { it.value to it.index }
                ?: emptyMap()

            val nodesByName = LinkedHashMap<String, ProxyNodeInfo>(proxiesMap.size)
            val groups = ArrayList<ProxyGroupInfo>()

            for ((name, dto) in proxiesMap) {
                val latestDelay = dto.history.lastOrNull()?.delay ?: 0
                nodesByName[name] = ProxyNodeInfo(name = name, type = dto.type, delayMs = latestDelay)

                if (dto.type in groupTypes && !dto.hidden && dto.all.isNotEmpty()) {
                    if (name == "GLOBAL" && !includeGlobal) continue
                    groups += ProxyGroupInfo(
                        name = name,
                        type = dto.type,
                        now = dto.now,
                        all = dto.all,
                        isSelectable = dto.type == "Selector"
                    )
                }
            }

            groups.sortWith(
                compareBy<ProxyGroupInfo> { if (it.name == "GLOBAL") -1 else globalOrder[it.name] ?: Int.MAX_VALUE }
                    .thenBy { it.name }
            )
            return ProxiesSnapshot(groups = groups, nodesByName = nodesByName)
        }

        fun parseDelayMap(rawJson: String): Map<String, Int> {
            if (rawJson.isBlank()) return emptyMap()
            val rawMap = runCatching {
                jsonCodec.decodeFromString<Map<String, Int>>(rawJson)
            }.getOrDefault(emptyMap())
            if (rawMap.isEmpty()) return emptyMap()
            val result = LinkedHashMap<String, Int>(rawMap.size)
            for ((k, delay) in rawMap) {
                if (delay > 0) result[k] = delay
            }
            return result
        }

        fun parseTrafficSample(rawJson: String): TrafficSample? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val dto = jsonCodec.decodeFromString<TrafficDto>(rawJson)
                TrafficSample(
                    upBps = dto.up,
                    downBps = dto.down,
                    upTotalBytes = dto.upTotal,
                    downTotalBytes = dto.downTotal
                )
            }.getOrNull()
        }

        fun parseConnectionsSnapshot(rawJson: String): ConnectionsSnapshot? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val dto = jsonCodec.decodeFromString<ConnectionsResponseDto>(rawJson)
                val items = dto.connections?.mapNotNull { entry ->
                    if (entry.id.isEmpty()) return@mapNotNull null
                    val meta = entry.metadata
                    val host = meta?.host.orEmpty()
                        .ifBlank { meta?.sniffHost.orEmpty() }
                        .ifBlank { meta?.destinationIP.orEmpty() }
                    ConnectionItem(
                        id = entry.id,
                        host = host.ifBlank { "(unknown)" },
                        destinationPort = meta?.destinationPort.orEmpty(),
                        network = meta?.network.orEmpty().uppercase(),
                        inboundType = meta?.type.orEmpty(),
                        rule = entry.rule,
                        rulePayload = entry.rulePayload,
                        chainText = entry.chains.asReversed().joinToString(" → "),
                        uploadBytes = entry.upload,
                        downloadBytes = entry.download,
                        startIso = entry.start
                    )
                } ?: emptyList()

                ConnectionsSnapshot(
                    uploadTotal = dto.uploadTotal,
                    downloadTotal = dto.downloadTotal,
                    connections = items
                )
            }.getOrNull()
        }

        fun parseLogLine(rawJson: String): Pair<String, String>? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val dto = jsonCodec.decodeFromString<LogLineDto>(rawJson)
                if (dto.payload.isBlank()) null else (dto.type to dto.payload)
            }.getOrNull()
        }
    }
}
