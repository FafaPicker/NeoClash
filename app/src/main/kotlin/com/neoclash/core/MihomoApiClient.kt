package com.neoclash.core

import com.neoclash.data.ProxyMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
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
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun snapshot(): List<LogEntry> = entries.toList()
}

class MihomoApiClient(
    private val portProvider: () -> Int,
    private val secret: String
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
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
        val payload = """{"name":${jsonCodec.encodeToString(kotlinx.serialization.json.JsonPrimitive(nodeName))}}"""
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
        private val jsonCodec = Json { ignoreUnknownKeys = true }
        private val groupTypes = setOf("Selector", "URLTest", "Fallback", "LoadBalance")

        fun parseProxiesSnapshot(rawJson: String, includeGlobal: Boolean = false): ProxiesSnapshot {
            if (rawJson.isBlank()) return ProxiesSnapshot(emptyList(), emptyMap())
            val root = jsonCodec.parseToJsonElement(rawJson).jsonObject
            val proxiesObj = root["proxies"] as? JsonObject
                ?: return ProxiesSnapshot(emptyList(), emptyMap())

            val globalOrder = (proxiesObj["GLOBAL"] as? JsonObject)
                ?.get("all")
                ?.takeIf { it !is JsonNull }
                ?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.withIndex()
                ?.associate { it.value to it.index }
                ?: emptyMap()

            val nodesByName = LinkedHashMap<String, ProxyNodeInfo>(proxiesObj.size)
            val groups = ArrayList<ProxyGroupInfo>()

            for ((name, element) in proxiesObj) {
                val obj = element as? JsonObject ?: continue
                val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val latestDelay = obj["history"]
                    ?.takeIf { it !is JsonNull }
                    ?.jsonArray
                    ?.lastOrNull()
                    ?.let { (it as? JsonObject)?.get("delay")?.jsonPrimitive?.intOrNull }
                    ?: 0

                nodesByName[name] = ProxyNodeInfo(name = name, type = type, delayMs = latestDelay)

                val allMembers = obj["all"]
                    ?.takeIf { it !is JsonNull }
                    ?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?: emptyList()
                val hidden = obj["hidden"]?.jsonPrimitive?.booleanOrNull == true
                if (type in groupTypes && !hidden && allMembers.isNotEmpty()) {
                    if (name == "GLOBAL" && !includeGlobal) continue
                    groups += ProxyGroupInfo(
                        name = name,
                        type = type,
                        now = obj["now"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        all = allMembers,
                        isSelectable = type == "Selector"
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
            val obj = jsonCodec.parseToJsonElement(rawJson) as? JsonObject ?: return emptyMap()
            val result = LinkedHashMap<String, Int>(obj.size)
            for ((k, v) in obj) {
                val delay = v.jsonPrimitive.intOrNull ?: continue
                if (delay > 0) result[k] = delay
            }
            return result
        }

        fun parseTrafficSample(rawJson: String): TrafficSample? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val obj = jsonCodec.parseToJsonElement(rawJson).jsonObject
                TrafficSample(
                    upBps = obj["up"]?.jsonPrimitive?.longOrNull ?: 0L,
                    downBps = obj["down"]?.jsonPrimitive?.longOrNull ?: 0L,
                    upTotalBytes = obj["upTotal"]?.jsonPrimitive?.longOrNull ?: 0L,
                    downTotalBytes = obj["downTotal"]?.jsonPrimitive?.longOrNull ?: 0L
                )
            }.getOrNull()
        }

        fun parseConnectionsSnapshot(rawJson: String): ConnectionsSnapshot? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val obj = jsonCodec.parseToJsonElement(rawJson).jsonObject
                val connsArray = obj["connections"]?.takeIf { it !is JsonNull }?.jsonArray
                val items = connsArray?.mapNotNull { elem ->
                    val item = elem as? JsonObject ?: return@mapNotNull null
                    val id = item["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val meta = item["metadata"] as? JsonObject
                    val host = meta?.get("host")?.jsonPrimitive?.contentOrNull.orEmpty()
                        .ifBlank { meta?.get("sniffHost")?.jsonPrimitive?.contentOrNull.orEmpty() }
                        .ifBlank { meta?.get("destinationIP")?.jsonPrimitive?.contentOrNull.orEmpty() }
                    val port = meta?.get("destinationPort")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val network = meta?.get("network")?.jsonPrimitive?.contentOrNull.orEmpty().uppercase()
                    val inboundType = meta?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val chains = item["chains"]
                        ?.takeIf { it !is JsonNull }
                        ?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?: emptyList()
                    ConnectionItem(
                        id = id,
                        host = host.ifBlank { "(unknown)" },
                        destinationPort = port,
                        network = network,
                        inboundType = inboundType,
                        rule = item["rule"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        rulePayload = item["rulePayload"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        chainText = chains.reversed().joinToString(" → "),
                        uploadBytes = item["upload"]?.jsonPrimitive?.longOrNull ?: 0L,
                        downloadBytes = item["download"]?.jsonPrimitive?.longOrNull ?: 0L,
                        startIso = item["start"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                } ?: emptyList()

                ConnectionsSnapshot(
                    uploadTotal = obj["uploadTotal"]?.jsonPrimitive?.longOrNull ?: 0L,
                    downloadTotal = obj["downloadTotal"]?.jsonPrimitive?.longOrNull ?: 0L,
                    connections = items
                )
            }.getOrNull()
        }

        fun parseLogLine(rawJson: String): Pair<String, String>? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val obj = jsonCodec.parseToJsonElement(rawJson).jsonObject
                val level = obj["type"]?.jsonPrimitive?.contentOrNull ?: "info"
                val payload = obj["payload"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (payload.isBlank()) null else (level to payload)
            }.getOrNull()
        }
    }
}
