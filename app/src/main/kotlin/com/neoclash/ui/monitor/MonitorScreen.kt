package com.neoclash.ui.monitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.neoclash.NeoClashApp
import com.neoclash.core.ConnectionItem
import com.neoclash.core.ConnectionsSnapshot
import com.neoclash.core.MihomoApiClient
import com.neoclash.core.VpnState
import com.neoclash.ui.MainSessionViewModel
import com.neoclash.ui.common.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MonitorScreen(
    app: NeoClashApp,
    sessionVm: MainSessionViewModel,
    modifier: Modifier = Modifier
) {
    val coreStatus by app.coreController.status.collectAsStateWithLifecycle()
    val subTab = sessionVm.monitorSubTab

    Column(modifier = modifier.fillMaxSize()) {
        val tabs = listOf("活跃连接", "实时日志")
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            tabs.forEachIndexed { idx, label ->
                SegmentedButton(
                    selected = subTab == idx,
                    onClick = { sessionVm.monitorSubTab = idx },
                    shape = SegmentedButtonDefaults.itemShape(idx, tabs.size)
                ) {
                    Text(label)
                }
            }
        }

        if (coreStatus.state != VpnState.ACTIVE || coreStatus.controllerPort <= 0) {
            Box(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "代理未运行，连接后可在此查看实时连接与核心日志。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return
        }

        if (subTab == 0) {
            ConnectionsSubPage(app = app, controllerPort = coreStatus.controllerPort)
        } else {
            LogsSubPage(app = app, sessionVm = sessionVm, controllerPort = coreStatus.controllerPort)
        }
    }
}

@Composable
private fun ConnectionsSubPage(
    app: NeoClashApp,
    controllerPort: Int
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var snapshot by remember { mutableStateOf(ConnectionsSnapshot(0L, 0L, emptyList())) }
    var search by remember { mutableStateOf("") }

    LaunchedEffect(lifecycleOwner, controllerPort) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            app.apiClient.connectionsFlow(intervalMs = 1000)
                .mapNotNull(MihomoApiClient::parseConnectionsSnapshot)
                .flowOn(Dispatchers.Default)
                .catch { }
                .collect { snapshot = it }
        }
    }

    val filtered = remember(snapshot.connections, search) {
        val q = search.trim()
        if (q.isEmpty()) snapshot.connections
        else snapshot.connections.filter {
            it.host.contains(q, ignoreCase = true) ||
                it.rule.contains(q, ignoreCase = true) ||
                it.chainText.contains(q, ignoreCase = true)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text("过滤域名、规则或链路") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${filtered.size} 条连接 · ↑${formatBytes(snapshot.uploadTotal)} ↓${formatBytes(snapshot.downloadTotal)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(
                enabled = snapshot.connections.isNotEmpty(),
                onClick = {
                    scope.launch { runCatching { app.apiClient.closeAllConnections() } }
                }
            ) { Text("全部断开") }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(filtered, key = { it.id }) { item ->
                ConnectionCard(
                    item = item,
                    onClose = {
                        scope.launch { runCatching { app.apiClient.closeConnection(item.id) } }
                    }
                )
            }
        }
    }
}

@Composable
private fun ConnectionCard(
    item: ConnectionItem,
    onClose: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val target = if (item.destinationPort.isNotBlank()) {
                    "${item.host}:${item.destinationPort}"
                } else {
                    item.host
                }
                Text(
                    target,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onClose) { Text("断开") }
            }

            val ruleText = if (item.rulePayload.isNotBlank()) "${item.rule} (${item.rulePayload})" else item.rule
            Text(
                "${item.network} · ${ruleText.ifBlank { "-" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    item.chainText.ifBlank { "-" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "↑${formatBytes(item.uploadBytes)} ↓${formatBytes(item.downloadBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogsSubPage(
    app: NeoClashApp,
    sessionVm: MainSessionViewModel,
    controllerPort: Int
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val ringBuffer = sessionVm.logRingBuffer
    val level = sessionVm.logLevel
    val entries = sessionVm.logEntries

    var search by remember { mutableStateOf("") }
    var paused by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner, controllerPort, level, paused) {
        if (paused) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Decode off the main thread and batch bursts into ~150ms windows to preserve 120Hz scrolling.
            val pending = Channel<Pair<String, String>>(Channel.UNLIMITED)
            val producer = launch {
                app.apiClient.logsFlow(level = level)
                    .mapNotNull(MihomoApiClient::parseLogLine)
                    .flowOn(Dispatchers.Default)
                    .catch { }
                    .collect { pending.trySend(it) }
            }
            val batch = ArrayList<Pair<String, String>>(64)
            try {
                for (first in pending) {
                    batch.clear()
                    batch.add(first)
                    while (true) {
                        val next = pending.tryReceive().getOrNull() ?: break
                        batch.add(next)
                    }
                    ringBuffer.appendBatch(batch)
                    sessionVm.logEntries = ringBuffer.snapshot()
                    delay(150L)
                }
            } finally {
                producer.cancel()
                pending.close()
            }
        }
    }

    val filtered = remember(entries, search) {
        val q = search.trim()
        val list = if (q.isEmpty()) entries else entries.filter {
            it.payload.contains(q, ignoreCase = true) || it.level.contains(q, ignoreCase = true)
        }
        list.asReversed()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        val levels = listOf("info", "warning", "error", "debug")
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            levels.forEachIndexed { idx, candidate ->
                SegmentedButton(
                    selected = level == candidate,
                    onClick = { sessionVm.logLevel = candidate },
                    shape = SegmentedButtonDefaults.itemShape(idx, levels.size)
                ) {
                    Text(candidate.uppercase(), maxLines = 1)
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text("过滤日志关键字") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { paused = !paused }) {
                Text(if (paused) "继续" else "暂停")
            }
            TextButton(onClick = {
                ringBuffer.clear()
                sessionVm.logEntries = emptyList()
            }) { Text("清空") }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(filtered, key = { it.id }) { entry ->
                val levelColor = when (entry.level.lowercase()) {
                    "error" -> MaterialTheme.colorScheme.error
                    "warning" -> Color(0xFFEF6C00)
                    "debug" -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.primary
                }
                Text(
                    "[${entry.level.uppercase()}] ${entry.payload}",
                    style = MaterialTheme.typography.bodySmall,
                    color = levelColor
                )
            }
        }
    }
}
