package com.neoclash.data

import android.content.Context
import com.neoclash.core.ProxiesSnapshot
import com.neoclash.core.ProxyGroupInfo
import com.neoclash.core.ProxyNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
private data class CachedProfileProxies(
    val snapshot: ProxiesSnapshot,
    val pendingSelections: Map<String, String> = emptyMap()
)

/**
 * Lightweight per-profile offline cache & pre-selection store so users can inspect
 * and pre-select proxy nodes while STOPPED without loading libgojni.so.
 */
class ProxySnapshotStore(context: Context) {

    private val cacheDir = File(context.filesDir, "proxy_cache")
    private val ioMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private fun cacheFile(profileId: String): File = File(cacheDir, "$profileId.json")

    suspend fun loadOfflineSnapshot(
        profileId: String,
        yamlFile: File,
        includeGlobal: Boolean
    ): Pair<ProxiesSnapshot, Boolean> = withContext(Dispatchers.IO) {
        val cached = ioMutex.withLock { readCacheLocked(profileId) }
        val base = if (cached != null && cached.snapshot.groups.isNotEmpty()) {
            cached.snapshot
        } else if (yamlFile.exists() && yamlFile.length() > 0L) {
            runCatching { ProfileYamlPreviewParser.parse(yamlFile.readText()) }
                .getOrDefault(ProxiesSnapshot(emptyList(), emptyMap()))
        } else {
            ProxiesSnapshot(emptyList(), emptyMap())
        }

        val pending = cached?.pendingSelections.orEmpty()
        val withPending = applyPendingSelections(base, pending)
        val filteredGroups = if (includeGlobal) {
            withPending.groups
        } else {
            withPending.groups.filterNot { it.name == "GLOBAL" }
        }
        val clearedDelays = withPending.nodesByName.mapValues { (_, info) -> info.copy(delayMs = 0) }
        ProxiesSnapshot(filteredGroups, clearedDelays) to pending.isNotEmpty()
    }

    suspend fun saveLiveSnapshot(profileId: String, snapshot: ProxiesSnapshot) =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val existingPending = readCacheLocked(profileId)?.pendingSelections.orEmpty()
                writeCacheLocked(
                    profileId,
                    CachedProfileProxies(snapshot = snapshot, pendingSelections = existingPending)
                )
            }
        }

    suspend fun savePendingSelection(
        profileId: String,
        currentSnapshot: ProxiesSnapshot,
        groupName: String,
        nodeName: String
    ) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val existing = readCacheLocked(profileId)
            val nextPending = existing?.pendingSelections.orEmpty() + (groupName to nodeName)
            val baseSnapshot = existing?.snapshot?.takeIf { it.groups.isNotEmpty() } ?: currentSnapshot
            writeCacheLocked(
                profileId,
                CachedProfileProxies(snapshot = baseSnapshot, pendingSelections = nextPending)
            )
        }
    }

    suspend fun peekPendingSelections(profileId: String): Map<String, String> =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                readCacheLocked(profileId)?.pendingSelections.orEmpty()
            }
        }

    suspend fun removePendingSelections(profileId: String, groupNames: Set<String>) =
        withContext(Dispatchers.IO) {
            if (groupNames.isEmpty()) return@withContext
            ioMutex.withLock {
                val existing = readCacheLocked(profileId) ?: return@withLock
                val remaining = existing.pendingSelections.filterKeys { it !in groupNames }
                if (remaining.size != existing.pendingSelections.size) {
                    writeCacheLocked(profileId, existing.copy(pendingSelections = remaining))
                }
            }
        }

    suspend fun consumePendingSelections(profileId: String): Map<String, String> =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val existing = readCacheLocked(profileId) ?: return@withLock emptyMap()
                if (existing.pendingSelections.isEmpty()) return@withLock emptyMap()
                val pending = existing.pendingSelections
                writeCacheLocked(profileId, existing.copy(pendingSelections = emptyMap()))
                pending
            }
        }

    suspend fun clearProfileCache(profileId: String) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            cacheFile(profileId).delete()
        }
    }

    private fun readCacheLocked(profileId: String): CachedProfileProxies? {
        val file = cacheFile(profileId)
        if (!file.exists()) return null
        return runCatching {
            json.decodeFromString<CachedProfileProxies>(file.readText())
        }.getOrNull()
    }

    private fun writeCacheLocked(profileId: String, data: CachedProfileProxies) {
        cacheDir.mkdirs()
        val target = cacheFile(profileId)
        val tmp = File(cacheDir, "$profileId.json.tmp")
        tmp.writeText(json.encodeToString(data))
        if (!tmp.renameTo(target)) {
            target.writeText(json.encodeToString(data))
            tmp.delete()
        }
    }

    companion object {
        fun applyPendingSelections(
            snapshot: ProxiesSnapshot,
            pending: Map<String, String>
        ): ProxiesSnapshot {
            if (pending.isEmpty()) return snapshot
            val updatedGroups = snapshot.groups.map { group ->
                val chosen = pending[group.name]
                if (chosen != null && group.isSelectable && chosen in group.all) {
                    group.copy(now = chosen)
                } else {
                    group
                }
            }
            return snapshot.copy(groups = updatedGroups)
        }
    }
}

/**
 * Zero-dependency fallback parser extracting `proxies` and `proxy-groups` from standard
 * Clash/mihomo YAML (both block-map and flow-map styles) for offline preview before first connect.
 */
object ProfileYamlPreviewParser {

    private data class RawGroup(
        var name: String = "",
        var type: String = "",
        var hidden: Boolean = false,
        var includeAll: Boolean = false,
        var filter: String = "",
        var excludeFilter: String = "",
        val members: MutableList<String> = mutableListOf()
    )

    private val typeNormalization = mapOf(
        "select" to "Selector",
        "selector" to "Selector",
        "url-test" to "URLTest",
        "urltest" to "URLTest",
        "fallback" to "Fallback",
        "load-balance" to "LoadBalance",
        "loadbalance" to "LoadBalance"
    )

    fun parse(yamlText: String): ProxiesSnapshot {
        val nodes = LinkedHashMap<String, ProxyNodeInfo>()
        nodes["DIRECT"] = ProxyNodeInfo("DIRECT", "Direct", 0)
        nodes["REJECT"] = ProxyNodeInfo("REJECT", "Reject", 0)

        val rawGroups = ArrayList<RawGroup>()
        val inlineProxyNames = ArrayList<String>()
        var section = ""
        var currentProxyName: String? = null
        var currentProxyType: String? = null
        var currentGroup: RawGroup? = null
        var groupItemIndent = -1
        var inGroupProxiesList = false

        fun flushProxy() {
            val n = currentProxyName?.takeIf { it.isNotBlank() } ?: return
            if (n !in nodes) inlineProxyNames += n
            nodes[n] = ProxyNodeInfo(n, normalizeProtocol(currentProxyType.orEmpty()), 0)
            currentProxyName = null
            currentProxyType = null
        }

        fun flushGroup() {
            val g = currentGroup ?: return
            if (g.name.isNotBlank()) rawGroups += g
            currentGroup = null
            inGroupProxiesList = false
        }

        for (rawLine in yamlText.lineSequence()) {
            val cleaned = stripInlineComment(rawLine)
            val trimmed = cleaned.trim()
            if (trimmed.isEmpty()) continue

            val indent = cleaned.indexOfFirst { it != ' ' && it != '\t' }.coerceAtLeast(0)
            if (indent == 0 && !trimmed.startsWith("-")) {
                flushProxy()
                flushGroup()
                groupItemIndent = -1
                section = when {
                    trimmed.startsWith("proxies:") -> "proxies"
                    trimmed.startsWith("proxy-groups:") -> "proxy-groups"
                    else -> ""
                }
                continue
            }

            when (section) {
                "proxies" -> {
                    if (trimmed.startsWith("-")) {
                        flushProxy()
                        val body = trimmed.removePrefix("-").trim()
                        if (body.startsWith("{")) {
                            val fields = parseFlowMap(body)
                            val n = fields["name"].orEmpty()
                            if (n.isNotBlank()) {
                                if (n !in nodes) inlineProxyNames += n
                                nodes[n] = ProxyNodeInfo(n, normalizeProtocol(fields["type"].orEmpty()), 0)
                            }
                        } else {
                            parseKeyValue(body)?.let { (k, v) ->
                                if (k == "name") currentProxyName = v
                                if (k == "type") currentProxyType = v
                            }
                        }
                    } else {
                        parseKeyValue(trimmed)?.let { (k, v) ->
                            if (k == "name") currentProxyName = v
                            if (k == "type") currentProxyType = v
                        }
                    }
                }
                "proxy-groups" -> {
                    val isNewGroupEntry = trimmed.startsWith("-") &&
                        (!inGroupProxiesList || (groupItemIndent >= 0 && indent <= groupItemIndent))
                    if (isNewGroupEntry) {
                        flushGroup()
                        if (groupItemIndent < 0) groupItemIndent = indent
                        val body = trimmed.removePrefix("-").trim()
                        if (body.startsWith("{")) {
                            val fields = parseFlowMap(body)
                            val g = RawGroup(
                                name = fields["name"].orEmpty(),
                                type = fields["type"].orEmpty(),
                                hidden = fields["hidden"].equals("true", ignoreCase = true),
                                includeAll = fields["include-all"].equals("true", ignoreCase = true) ||
                                    fields["include-all-proxies"].equals("true", ignoreCase = true),
                                filter = fields["filter"].orEmpty(),
                                excludeFilter = fields["exclude-filter"].orEmpty()
                            )
                            fields["proxies"]?.let { g.members.addAll(parseFlowList(it)) }
                            if (g.name.isNotBlank()) rawGroups += g
                        } else {
                            val g = RawGroup()
                            currentGroup = g
                            parseKeyValue(body)?.let { (k, v) -> applyGroupField(g, k, v) }
                            inGroupProxiesList = body.startsWith("proxies:") && !body.contains("[")
                        }
                    } else if (inGroupProxiesList && trimmed.startsWith("-")) {
                        val member = unquote(trimmed.removePrefix("-").trim())
                        if (member.isNotBlank()) currentGroup?.members?.add(member)
                    } else {
                        val g = currentGroup ?: continue
                        val kv = parseKeyValue(trimmed) ?: continue
                        if (kv.first == "proxies") {
                            if (kv.second.startsWith("[")) {
                                g.members.addAll(parseFlowList(kv.second))
                                inGroupProxiesList = false
                            } else {
                                inGroupProxiesList = true
                            }
                        } else {
                            inGroupProxiesList = false
                            applyGroupField(g, kv.first, kv.second)
                        }
                    }
                }
            }
        }
        flushProxy()
        flushGroup()

        val groups = rawGroups.mapNotNull { g ->
            val normType = typeNormalization[g.type.lowercase()] ?: return@mapNotNull null
            if (g.hidden) return@mapNotNull null
            val allMembers = LinkedHashSet<String>(g.members)
            if (g.includeAll) {
                val includeRegex = g.filter.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
                val excludeRegex = g.excludeFilter.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
                for (proxyName in inlineProxyNames) {
                    if (includeRegex != null && !includeRegex.containsMatchIn(proxyName)) continue
                    if (excludeRegex != null && excludeRegex.containsMatchIn(proxyName)) continue
                    allMembers += proxyName
                }
            }
            if (allMembers.isEmpty()) return@mapNotNull null
            val memberList = allMembers.toList()
            nodes[g.name] = ProxyNodeInfo(g.name, normType, 0)
            ProxyGroupInfo(
                name = g.name,
                type = normType,
                now = memberList.first(),
                all = memberList,
                isSelectable = normType == "Selector"
            )
        }
        return ProxiesSnapshot(groups = groups, nodesByName = nodes)
    }

    private fun applyGroupField(group: RawGroup, key: String, value: String) {
        when (key) {
            "name" -> group.name = value
            "type" -> group.type = value
            "hidden" -> group.hidden = value.equals("true", ignoreCase = true)
            "include-all", "include-all-proxies" ->
                group.includeAll = group.includeAll || value.equals("true", ignoreCase = true)
            "filter" -> group.filter = value
            "exclude-filter" -> group.excludeFilter = value
            "proxies" -> if (value.startsWith("[")) group.members.addAll(parseFlowList(value))
        }
    }

    private fun normalizeProtocol(raw: String): String = when (raw.lowercase()) {
        "ss" -> "Shadowsocks"
        "ssr" -> "ShadowsocksR"
        "vmess" -> "VMess"
        "vless" -> "VLESS"
        "trojan" -> "Trojan"
        "hysteria2", "hy2" -> "Hysteria2"
        "tuic" -> "TUIC"
        "socks5" -> "Socks5"
        "http" -> "HTTP"
        "wireguard" -> "WireGuard"
        "anytls" -> "AnyTLS"
        "" -> "Node"
        else -> raw
    }

    private fun parseKeyValue(text: String): Pair<String, String>? {
        val idx = text.indexOf(':')
        if (idx <= 0) return null
        val key = unquote(text.substring(0, idx).trim())
        val value = unquote(text.substring(idx + 1).trim())
        return key to value
    }

    private fun parseFlowMap(text: String): Map<String, String> {
        val inner = text.trim().removePrefix("{").removeSuffix("}")
        val result = LinkedHashMap<String, String>()
        for (entry in splitTopLevel(inner, ',')) {
            val idx = entry.indexOf(':')
            if (idx <= 0) continue
            val k = unquote(entry.substring(0, idx).trim())
            val v = entry.substring(idx + 1).trim()
            result[k] = if (v.startsWith("[")) v else unquote(v)
        }
        return result
    }

    private fun parseFlowList(text: String): List<String> {
        val inner = text.trim().removePrefix("[").removeSuffix("]")
        return splitTopLevel(inner, ',')
            .map { unquote(it.trim()) }
            .filter { it.isNotEmpty() }
    }

    private fun splitTopLevel(text: String, delimiter: Char): List<String> {
        val out = ArrayList<String>()
        val buf = StringBuilder()
        var inSingle = false
        var inDouble = false
        var bracketDepth = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                inDouble && ch == '\\' && i + 1 < text.length -> {
                    buf.append(ch).append(text[i + 1])
                    i += 2
                    continue
                }
                inSingle && ch == '\'' && i + 1 < text.length && text[i + 1] == '\'' -> {
                    buf.append("''")
                    i += 2
                    continue
                }
                ch == '\'' && !inDouble -> { inSingle = !inSingle; buf.append(ch) }
                ch == '"' && !inSingle -> { inDouble = !inDouble; buf.append(ch) }
                !inSingle && !inDouble && (ch == '[' || ch == '{') -> { bracketDepth++; buf.append(ch) }
                !inSingle && !inDouble && (ch == ']' || ch == '}') -> { bracketDepth--; buf.append(ch) }
                ch == delimiter && !inSingle && !inDouble && bracketDepth == 0 -> {
                    out += buf.toString()
                    buf.clear()
                }
                else -> buf.append(ch)
            }
            i++
        }
        if (buf.isNotEmpty()) out += buf.toString()
        return out
    }

    private fun stripInlineComment(line: String): String {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                inDouble && ch == '\\' && i + 1 < line.length -> {
                    i += 2
                    continue
                }
                inSingle && ch == '\'' && i + 1 < line.length && line[i + 1] == '\'' -> {
                    i += 2
                    continue
                }
                ch == '\'' && !inDouble -> inSingle = !inSingle
                ch == '"' && !inSingle -> inDouble = !inDouble
                ch == '#' && !inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace()) -> {
                    return line.substring(0, i)
                }
            }
            i++
        }
        return line
    }

    private fun unquote(value: String): String {
        if (value.length >= 2) {
            if (value.startsWith("\"") && value.endsWith("\"")) {
                return unescapeDoubleQuoted(value.substring(1, value.length - 1))
            }
            if (value.startsWith("'") && value.endsWith("'")) {
                return value.substring(1, value.length - 1).replace("''", "'")
            }
        }
        return value
    }

    // YAML double-quoted scalars encode emoji as \UXXXXXXXX or \uXXXX sequences; mihomo decodes them via yaml.v3
    // when connected, so the offline preview parser must decode them too.
    private fun unescapeDoubleQuoted(raw: String): String {
        if ('\\' !in raw) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '\\' || i + 1 >= raw.length) {
                sb.append(ch)
                i++
                continue
            }
            val next = raw[i + 1]
            when (next) {
                '0' -> { sb.append('\u0000'); i += 2 }
                'a' -> { sb.append('\u0007'); i += 2 }
                'b' -> { sb.append('\b'); i += 2 }
                't', '\t' -> { sb.append('\t'); i += 2 }
                'n' -> { sb.append('\n'); i += 2 }
                'v' -> { sb.append('\u000B'); i += 2 }
                'f' -> { sb.append('\u000C'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                'e' -> { sb.append('\u001B'); i += 2 }
                ' ' -> { sb.append(' '); i += 2 }
                '"' -> { sb.append('"'); i += 2 }
                '/' -> { sb.append('/'); i += 2 }
                '\\' -> { sb.append('\\'); i += 2 }
                'N' -> { sb.append('\u0085'); i += 2 }
                '_' -> { sb.append('\u00A0'); i += 2 }
                'L' -> { sb.append('\u2028'); i += 2 }
                'P' -> { sb.append('\u2029'); i += 2 }
                'x' -> {
                    val cp = parseHexCodePoint(raw, i + 2, 2)
                    if (cp != null) { sb.append(cp.toChar()); i += 4 } else { sb.append(ch).append(next); i += 2 }
                }
                'u' -> {
                    val cp = parseHexCodePoint(raw, i + 2, 4)
                    if (cp != null) { sb.append(cp.toChar()); i += 6 } else { sb.append(ch).append(next); i += 2 }
                }
                'U' -> {
                    val cp = parseHexCodePoint(raw, i + 2, 8)
                    if (cp != null && Character.isValidCodePoint(cp)) {
                        sb.appendCodePoint(cp)
                        i += 10
                    } else {
                        sb.append(ch).append(next)
                        i += 2
                    }
                }
                else -> { sb.append(ch).append(next); i += 2 }
            }
        }
        return sb.toString()
    }

    private fun parseHexCodePoint(text: String, start: Int, digitCount: Int): Int? {
        if (start + digitCount > text.length) return null
        return text.substring(start, start + digitCount).toIntOrNull(16)
    }
}
