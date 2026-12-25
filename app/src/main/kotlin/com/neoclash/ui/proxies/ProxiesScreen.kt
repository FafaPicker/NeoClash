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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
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
import com.neoclash.data.SubscriptionProfile
import com.neoclash.data.UserSettings
import com.neoclash.ui.MainSessionViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// Kotlin's runCatching swallows CancellationException, which leaks Compose cancellation messages into UI state.
internal inline fun <R> runCatchingNonCancellation(block: () -> R): Result<R> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }

internal fun resolveProxiesLoadKey(
    state: VpnState,
    controllerPort: Int,
    settings: UserSettings?,
    profiles: List<SubscriptionProfile>
): String? {
    if (settings == null) return null
    val includeGlobal = settings.proxyMode == ProxyMode.GLOBAL
    val activeProfile = profiles.firstOrNull { it.id == settings.activeProfileId } ?: profiles.firstOrNull()
    return "$state:$controllerPort:$includeGlobal:${activeProfile?.id}:${activeProfile?.updatedAtEpochMs}"
}

@Composable
fun ProxiesScreen(
    app: NeoClashApp,
    sessionVm: MainSessionViewModel,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val coreStatus by app.coreController.status.collectAsStateWithLifecycle()
    val settingsState by app.preferences.settingsFlow.collectAsStateWithLifecycle(initialValue = null)
    val profiles by app.profileRepository.profiles.collectAsStateWithLifecycle()

    val snapshot = sessionVm.proxiesSnapshot
    val hasPendingOfflineSelection = sessionVm.hasPendingOfflineSelection
    var isLoading by remember { mutableStateOf(false) }
    var isTestingDelay by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Wait for DataStore's first emission so we don't briefly load profiles.firstOrNull() before switching to activeProfileId.
    val settings = settingsState
    val loadKey = resolveProxiesLoadKey(coreStatus.state, coreStatus.controllerPort, settings, profiles)
    if (settings == null || loadKey == null) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
        return
    }

    val isActive = coreStatus.state == VpnState.ACTIVE && coreStatus.controllerPort > 0
    val includeGlobal = settings.proxyMode == ProxyMode.GLOBAL
    val activeProfile = profiles.firstOrNull { it.id == settings.activeProfileId } ?: profiles.firstOrNull()

    suspend fun reloadProxies() {
        isLoading = true
        errorMessage = null
        if (isActive) {
            runCatchingNonCancellation {
                val fullSnapshot = app.apiClient.fetchProxies(includeGlobal = true)
                activeProfile?.id?.let { app.proxySnapshotStore.saveLiveSnapshot(it, fullSnapshot) }
                if (includeGlobal) {
                    fullSnapshot
                } else {
                    fullSnapshot.copy(groups = fullSnapshot.groups.filterNot { it.name == "GLOBAL" })
                }
            }.onSuccess { loaded ->
                sessionVm.proxiesSnapshot = loaded
                sessionVm.hasPendingOfflineSelection = false
                sessionVm.proxiesLoadedKey = loadKey
                if (sessionVm.selectedProxyGroupIndex >= loaded.groups.size) {
                    sessionVm.selectedProxyGroupIndex = 0
                }
            }.onFailure { err ->
                errorMessage = err.message
            }
        } else if (activeProfile != null) {
            runCatchingNonCancellation {
                app.proxySnapshotStore.loadOfflineSnapshot(
                    profileId = activeProfile.id,
                    yamlFile = app.profileRepository.getYamlFile(activeProfile.id),
                    includeGlobal = includeGlobal
                )
            }.onSuccess { (offlineSnap, hasPending) ->
                sessionVm.proxiesSnapshot = offlineSnap
                sessionVm.hasPendingOfflineSelection = hasPending
                sessionVm.proxiesLoadedKey = loadKey
                if (sessionVm.selectedProxyGroupIndex >= offlineSnap.groups.size) {
                    sessionVm.selectedProxyGroupIndex = 0
                }
            }.onFailure { err ->
                errorMessage = err.message
            }
        } else {
            sessionVm.proxiesSnapshot = ProxiesSnapshot(emptyList(), emptyMap())
            sessionVm.hasPendingOfflineSelection = false
            sessionVm.proxiesLoadedKey = loadKey
        }
        isLoading = false
    }

    LaunchedEffect(loadKey) {
        if (sessionVm.proxiesLoadedKey == loadKey && snapshot.groups.isNotEmpty()) {
            errorMessage = null
            return@LaunchedEffect
        }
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
                val safeInitial = sessionVm.selectedProxyGroupIndex.coerceIn(0, snapshot.groups.lastIndex)
                val pagerState = rememberPagerState(
                    initialPage = safeInitial,
                    pageCount = { snapshot.groups.size }
                )

                LaunchedEffect(pagerState.currentPage) {
                    sessionVm.selectedProxyGroupIndex = pagerState.currentPage
                }

                LaunchedEffect(snapshot.groups.size) {
                    if (pagerState.currentPage >= snapshot.groups.size) {
                        pagerState.scrollToPage(0)
                    }
                }

                val activeGroupIndex = pagerState.currentPage.coerceIn(0, snapshot.groups.lastIndex)

                ScrollableTabRow(
                    selectedTabIndex = activeGroupIndex,
                    edgePadding = 12.dp
                ) {
                    snapshot.groups.forEachIndexed { index, group ->
                        Tab(
                            selected = index == activeGroupIndex,
                            onClick = {
                                scope.launch { pagerState.animateScrollToPage(index) }
                            },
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

                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                ) { pageIndex ->
                    val currentGroup = snapshot.groups.getOrNull(pageIndex) ?: return@HorizontalPager
                    Column(modifier = Modifier.fillMaxSize()) {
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
                        }
                        errorMessage?.let { msg ->
                            Text(
                                msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 6.dp)
                            )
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
                                        if (!currentGroup.isSelectable || isSelected) return@ProxyNodeCard
                                        scope.launch {
                                            errorMessage = null
                                            if (isActive) {
                                                // Optimistically highlight immediately, then persist via REST API and rollback on error.
                                                val previousSnapshot = sessionVm.proxiesSnapshot
                                                val optimistic = previousSnapshot.copy(
                                                    groups = previousSnapshot.groups.map { g ->
                                                        if (g.name == currentGroup.name) g.copy(now = nodeName) else g
                                                    }
                                                )
                                                sessionVm.proxiesSnapshot = optimistic
                                                runCatchingNonCancellation {
                                                    app.apiClient.selectProxy(currentGroup.name, nodeName)
                                                }.onSuccess {
                                                    launch {
                                                        runCatchingNonCancellation {
                                                            app.coreController.closeStaleGroupConnections(currentGroup.name, nodeName)
                                                        }
                                                    }
                                                    launch {
                                                        runCatchingNonCancellation {
                                                            app.proxySnapshotStore.saveLiveSnapshot(activeProfile.id, optimistic)
                                                        }
                                                    }
                                                }.onFailure { err ->
                                                    sessionVm.proxiesSnapshot = previousSnapshot
                                                    errorMessage = err.message
                                                }
                                            } else {
                                                runCatchingNonCancellation {
                                                    app.proxySnapshotStore.savePendingSelection(
                                                        profileId = activeProfile.id,
                                                        currentSnapshot = sessionVm.proxiesSnapshot,
                                                        groupName = currentGroup.name,
                                                        nodeName = nodeName
                                                    )
                                                    sessionVm.proxiesSnapshot = ProxySnapshotStore.applyPendingSelections(
                                                        sessionVm.proxiesSnapshot,
                                                        mapOf(currentGroup.name to nodeName)
                                                    )
                                                    sessionVm.hasPendingOfflineSelection = true
                                                }.onFailure { errorMessage = it.message }
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        if (isActive && snapshot.groups.isNotEmpty()) {
            val currentGroup = snapshot.groups[sessionVm.selectedProxyGroupIndex.coerceIn(0, snapshot.groups.lastIndex)]
            ExtendedFloatingActionButton(
                onClick = {
                    if (isTestingDelay) return@ExtendedFloatingActionButton
                    scope.launch {
                        isTestingDelay = true
                        errorMessage = null
                        runCatchingNonCancellation {
                            val delays = app.apiClient.testGroupDelay(currentGroup.name)
                            if (delays.isNotEmpty()) {
                                val groupNames = sessionVm.proxiesSnapshot.groups.mapTo(HashSet()) { it.name }
                                val updatedNodes = sessionVm.proxiesSnapshot.nodesByName.toMutableMap()
                                for (member in currentGroup.all) {
                                    if (member in groupNames) continue
                                    val old = updatedNodes[member] ?: continue
                                    updatedNodes[member] = old.copy(delayMs = delays[member] ?: 0)
                                }
                                sessionVm.proxiesSnapshot = sessionVm.proxiesSnapshot.copy(nodesByName = updatedNodes)
                                if (!currentGroup.isSelectable) {
                                    reloadProxies()
                                }
                            } else {
                                reloadProxies()
                                if (errorMessage == null) {
                                    errorMessage = if (settings.enforceTlsVerify) {
                                        "测速失败（全部节点无响应）；当前已开启「强制节点 TLS 证书校验」，若订阅使用自签证书，请到「配置」页关闭后重试"
                                    } else {
                                        "测速失败（全部节点无响应），请检查网络、切换节点或更新订阅"
                                    }
                                }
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
