package com.neoclash.ui.proxies

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neoclash.NeoClashApp
import com.neoclash.core.ProxiesSnapshot
import com.neoclash.core.VpnState
import com.neoclash.data.ProxyMode
import com.neoclash.data.ProxySnapshotStore
import com.neoclash.data.UserSettings
import kotlinx.coroutines.launch

@Composable
fun ProxiesScreen(
    app: NeoClashApp,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val coreStatus by app.coreController.status.collectAsStateWithLifecycle()
    val settings by app.preferences.settingsFlow.collectAsStateWithLifecycle(initialValue = UserSettings())
    val profiles by app.profileRepository.profiles.collectAsStateWithLifecycle()

    var snapshot by remember { mutableStateOf(ProxiesSnapshot(emptyList(), emptyMap())) }
    var selectedTabIndex by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }
    var isTestingDelay by remember { mutableStateOf(false) }
    var hasPendingOfflineSelection by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val isActive = coreStatus.state == VpnState.ACTIVE && coreStatus.controllerPort > 0
    val includeGlobal = settings.proxyMode == ProxyMode.GLOBAL
    val activeProfile = profiles.firstOrNull { it.id == settings.activeProfileId } ?: profiles.firstOrNull()

    suspend fun reloadProxies() {
        isLoading = true
        errorMessage = null
        if (isActive) {
            runCatching {
                val fullSnapshot = app.apiClient.fetchProxies(includeGlobal = true)
                activeProfile?.id?.let { app.proxySnapshotStore.saveLiveSnapshot(it, fullSnapshot) }
                if (includeGlobal) {
                    fullSnapshot
                } else {
                    fullSnapshot.copy(groups = fullSnapshot.groups.filterNot { it.name == "GLOBAL" })
                }
            }.onSuccess { loaded ->
                snapshot = loaded
                hasPendingOfflineSelection = false
                if (selectedTabIndex >= loaded.groups.size) selectedTabIndex = 0
            }.onFailure { err ->
                errorMessage = err.message
            }
        } else if (activeProfile != null) {
            runCatching {
                app.proxySnapshotStore.loadOfflineSnapshot(
                    profileId = activeProfile.id,
                    yamlFile = app.profileRepository.getYamlFile(activeProfile.id),
                    includeGlobal = includeGlobal
                )
            }.onSuccess { (offlineSnap, hasPending) ->
                snapshot = offlineSnap
                hasPendingOfflineSelection = hasPending
                if (selectedTabIndex >= offlineSnap.groups.size) selectedTabIndex = 0
            }.onFailure { err ->
                errorMessage = err.message
            }
        } else {
            snapshot = ProxiesSnapshot(emptyList(), emptyMap())
            hasPendingOfflineSelection = false
        }
        isLoading = false
    }

    LaunchedEffect(
        coreStatus.state,
        coreStatus.controllerPort,
        includeGlobal,
        activeProfile?.id,
        activeProfile?.updatedAtEpochMs
    ) {
        reloadProxies()
    }

    if (activeProfile == null) {
        Box(
            modifier = modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "尚未添加订阅配置，请先在「配置」页导入订阅。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (!isActive) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val hint = if (hasPendingOfflineSelection) {
                        "离线预览 · 已预选节点，下次连接时自动生效（测速需连接代理）"
                    } else {
                        "离线预览 · 可提前点击节点预选，测速需连接代理"
                    }
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            if (snapshot.groups.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (isLoading) {
                        CircularProgressIndicator()
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            val emptyMsg = errorMessage ?: if (isActive) {
                                "暂无可展示的策略组"
                            } else {
                                "未能从本地订阅提取策略组（若使用远程 proxy-providers，请连接一次后即可离线浏览）"
                            }
                            Text(
                                emptyMsg,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = { scope.launch { reloadProxies() } }) {
                                Text("重新加载")
                            }
                        }
                    }
                }
            } else {
                val safeIndex = selectedTabIndex.coerceIn(0, snapshot.groups.lastIndex)
                val currentGroup = snapshot.groups[safeIndex]

                ScrollableTabRow(
                    selectedTabIndex = safeIndex,
                    edgePadding = 12.dp
                ) {
                    snapshot.groups.forEachIndexed { index, group ->
                        Tab(
                            selected = index == safeIndex,
                            onClick = { selectedTabIndex = index },
                            text = {
                                Text(
                                    group.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${currentGroup.type} · 当前：${currentGroup.now.ifBlank { "-" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    errorMessage?.let { msg ->
                        Text(
                            msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    contentPadding = PaddingValues(
                        start = 12.dp,
                        end = 12.dp,
                        bottom = if (isActive) 88.dp else 16.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(currentGroup.all, key = { "${currentGroup.name}:$it" }) { nodeName ->
                        val nodeInfo = snapshot.nodesByName[nodeName]
                        val isSelected = nodeName == currentGroup.now
                        val delayMs = if (isActive) (nodeInfo?.delayMs ?: 0) else 0
                        val protocol = nodeInfo?.type.orEmpty().ifBlank { "Node" }

                        ProxyNodeCard(
                            name = nodeName,
                            protocol = protocol,
                            delayMs = delayMs,
                            isSelected = isSelected,
                            enabled = currentGroup.isSelectable,
                            onClick = {
                                if (!currentGroup.isSelectable) return@ProxyNodeCard
                                scope.launch {
                                    errorMessage = null
                                    if (isActive) {
                                        runCatching {
                                            app.apiClient.selectProxy(currentGroup.name, nodeName)
                                            reloadProxies()
                                        }.onFailure { errorMessage = it.message }
                                    } else {
                                        runCatching {
                                            app.proxySnapshotStore.savePendingSelection(
                                                profileId = activeProfile.id,
                                                currentSnapshot = snapshot,
                                                groupName = currentGroup.name,
                                                nodeName = nodeName
                                            )
                                            snapshot = ProxySnapshotStore.applyPendingSelections(
                                                snapshot,
                                                mapOf(currentGroup.name to nodeName)
                                            )
                                            hasPendingOfflineSelection = true
                                        }.onFailure { errorMessage = it.message }
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }

        if (isActive && snapshot.groups.isNotEmpty()) {
            val currentGroup = snapshot.groups[selectedTabIndex.coerceIn(0, snapshot.groups.lastIndex)]
            ExtendedFloatingActionButton(
                onClick = {
                    if (isTestingDelay) return@ExtendedFloatingActionButton
                    scope.launch {
                        isTestingDelay = true
                        errorMessage = null
                        runCatching {
                            val delays = app.apiClient.testGroupDelay(currentGroup.name)
                            if (delays.isNotEmpty()) {
                                val updatedNodes = snapshot.nodesByName.toMutableMap()
                                for ((nodeName, delayVal) in delays) {
                                    val old = updatedNodes[nodeName]
                                    if (old != null) {
                                        updatedNodes[nodeName] = old.copy(delayMs = delayVal)
                                    }
                                }
                                snapshot = snapshot.copy(nodesByName = updatedNodes)
                            } else {
                                reloadProxies()
                            }
                        }.onFailure { errorMessage = "测速失败: ${it.message}" }
                        isTestingDelay = false
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                Text(if (isTestingDelay) "测速中..." else "并发测速")
            }
        }
    }
}

@Composable
private fun ProxyNodeCard(
    name: String,
    protocol: String,
    delayMs: Int,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val border = if (isSelected) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        null
    }
    val container = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        border = border,
        colors = CardDefaults.cardColors(containerColor = container)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                minLines = 2
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    protocol,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                val (delayText, delayColor) = when {
                    delayMs <= 0 -> "--" to MaterialTheme.colorScheme.onSurfaceVariant
                    delayMs < 150 -> "${delayMs}ms" to Color(0xFF2E7D32)
                    delayMs < 400 -> "${delayMs}ms" to Color(0xFFEF6C00)
                    else -> "${delayMs}ms" to MaterialTheme.colorScheme.error
                }
                Text(
                    delayText,
                    style = MaterialTheme.typography.labelSmall,
                    color = delayColor,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
