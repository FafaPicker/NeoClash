package com.neoclash.ui.home

import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.neoclash.NeoClashApp
import com.neoclash.core.MihomoApiClient
import com.neoclash.core.TrafficSample
import com.neoclash.core.VpnState
import com.neoclash.data.ProfileRepository
import com.neoclash.data.ProxyFetchFailedException
import com.neoclash.data.ProxyMode
import com.neoclash.data.SubscriptionProfile
import com.neoclash.data.UserSettings
import com.neoclash.service.NeoVpnService
import com.neoclash.ui.common.SubscriptionUserInfoView
import com.neoclash.ui.common.formatBytes
import com.neoclash.ui.common.formatDuration
import com.neoclash.ui.common.formatRate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    app: NeoClashApp,
    onNavigateToProfiles: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val coreStatus by app.coreController.status.collectAsStateWithLifecycle()
    val settings by app.preferences.settingsFlow.collectAsStateWithLifecycle(initialValue = UserSettings())
    val profiles by app.profileRepository.profiles.collectAsStateWithLifecycle()
    val activeProfile = profiles.firstOrNull { it.id == settings.activeProfileId } ?: profiles.firstOrNull()
    val insecureNodeCount by produceState(
        initialValue = 0,
        key1 = activeProfile?.id,
        key2 = activeProfile?.updatedAtEpochMs
    ) {
        value = if (activeProfile == null) {
            0
        } else {
            app.profileRepository.resolveInsecureNodeCount(activeProfile)
        }
    }

    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var isRefreshingSub by remember { mutableStateOf(false) }
    var profileMenuExpanded by remember { mutableStateOf(false) }
    var pendingDirectFallbackProfile by remember { mutableStateOf<SubscriptionProfile?>(null) }
    val appVersion = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            NeoVpnService.start(context)
        } else {
            feedbackMessage = "未授予系统 VPN 权限"
        }
    }

    fun requestStartVpn() {
        feedbackMessage = null
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            NeoVpnService.start(context)
        }
    }

    suspend fun refreshActiveProfile(target: SubscriptionProfile, allowDirectFallback: Boolean) {
        isRefreshingSub = true
        feedbackMessage = null
        try {
            app.profileRepository.fetchAndSaveProfile(
                name = target.name,
                url = target.url,
                existingId = target.id,
                useLocalProxy = coreStatus.state == VpnState.ACTIVE,
                mixedPort = coreStatus.mixedPort,
                proxySecret = app.coreController.proxySecret,
                allowDirectFallback = allowDirectFallback
            )
            if (coreStatus.state == VpnState.ACTIVE) {
                NeoVpnService.reload(context)
            } else {
                app.proxySnapshotStore.clearProfileCache(target.id)
            }
            feedbackMessage = "订阅「${target.name}」已更新"
        } catch (_: ProxyFetchFailedException) {
            pendingDirectFallbackProfile = target
        } catch (t: Throwable) {
            feedbackMessage = t.message
        } finally {
            isRefreshingSub = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Core connection status & action card
        val cardContainer = when (coreStatus.state) {
            VpnState.ACTIVE -> MaterialTheme.colorScheme.primaryContainer
            VpnState.STARTING, VpnState.STOPPING -> MaterialTheme.colorScheme.secondaryContainer
            VpnState.STOPPED -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = cardContainer)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val stateTitle = when (coreStatus.state) {
                        VpnState.STOPPED -> "已停止"
                        VpnState.STARTING -> "启动中..."
                        VpnState.ACTIVE -> "运行中"
                        VpnState.STOPPING -> "停止中..."
                    }
                    Text(
                        stateTitle,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (coreStatus.state == VpnState.ACTIVE) {
                        ActiveUptimeText(connectedSinceEpochMs = coreStatus.connectedSinceEpochMs)
                    }
                }

                val subtitle = when (coreStatus.state) {
                    VpnState.ACTIVE -> "当前配置：${coreStatus.activeProfileName ?: "-"}"
                    VpnState.STOPPED -> "零常驻转发，随时准备连接"
                    else -> "正在切换核心状态..."
                }
                Text(subtitle, style = MaterialTheme.typography.bodyMedium)

                if (coreStatus.isPrivateDnsActive) {
                    Text(
                        "检测到系统「私人 DNS」已开启，可能绕过 Fake-IP 分流规则",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                if (settings.enforceTlsVerify && insecureNodeCount > 0) {
                    Text(
                        "当前订阅有 $insecureNodeCount 个节点跳过证书校验，强制 TLS 校验可能导致连接与测速失败（可在「配置」页关闭）",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                (coreStatus.lastError ?: feedbackMessage)?.let { msg ->
                    Text(
                        msg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (coreStatus.state) {
                        VpnState.STOPPED -> {
                            Button(
                                enabled = profiles.isNotEmpty(),
                                onClick = { requestStartVpn() }
                            ) {
                                Text("连接代理")
                            }
                            if (profiles.isEmpty()) {
                                OutlinedButton(onClick = onNavigateToProfiles) {
                                    Text("去添加订阅")
                                }
                            }
                        }
                        VpnState.ACTIVE -> {
                            Button(
                                onClick = { app.coreController.requestStop() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Text("断开代理")
                            }
                            OutlinedButton(onClick = { NeoVpnService.reload(context) }) {
                                Text("热重载")
                            }
                        }
                        VpnState.STARTING, VpnState.STOPPING -> {
                            OutlinedButton(enabled = false, onClick = {}) {
                                Text("请稍候...")
                            }
                        }
                    }
                }
            }
        }

        // 2. Live traffic meter isolated in its own composable so 1Hz updates never recompose HomeScreen.
        LiveTrafficCard(
            apiClient = app.apiClient,
            isActive = coreStatus.state == VpnState.ACTIVE,
            controllerPort = coreStatus.controllerPort
        )

        // 3. Proxy mode segmented selector
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("代理模式", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ProxyMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = settings.proxyMode == mode,
                        onClick = {
                            if (settings.proxyMode == mode) return@SegmentedButton
                            scope.launch {
                                feedbackMessage = null
                                runCatching {
                                    app.preferences.setProxyMode(mode)
                                    if (coreStatus.state == VpnState.ACTIVE) {
                                        NeoVpnService.reload(context)
                                    }
                                }.onFailure { feedbackMessage = it.message }
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(index, ProxyMode.entries.size)
                    ) {
                        Text(mode.label)
                    }
                }
            }
        }

        // 4. Active subscription switcher & Userinfo quota bar
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("当前订阅", style = MaterialTheme.typography.titleSmall)
                    if (profiles.isNotEmpty()) {
                        Row {
                            if (profiles.size > 1) {
                                TextButton(onClick = { profileMenuExpanded = true }) {
                                    Text("切换 (${profiles.size})")
                                }
                                DropdownMenu(
                                    expanded = profileMenuExpanded,
                                    onDismissRequest = { profileMenuExpanded = false }
                                ) {
                                    profiles.forEach { item ->
                                        DropdownMenuItem(
                                            text = {
                                                val prefix = if (item.id == activeProfile?.id) "✓ " else ""
                                                Text("$prefix${item.name}")
                                            },
                                            onClick = {
                                                profileMenuExpanded = false
                                                scope.launch {
                                                    app.preferences.setActiveProfileId(item.id)
                                                    if (coreStatus.state == VpnState.ACTIVE) {
                                                        NeoVpnService.reload(context)
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                            if (activeProfile != null && activeProfile.url.isNotBlank()) {
                                TextButton(
                                    enabled = !isRefreshingSub,
                                    onClick = {
                                        scope.launch {
                                            refreshActiveProfile(activeProfile, allowDirectFallback = false)
                                        }
                                    }
                                ) {
                                    Text(if (isRefreshingSub) "更新中..." else "立即更新")
                                }
                            }
                        }
                    }
                }

                if (activeProfile == null) {
                    Text(
                        "尚未添加订阅配置，请前往「配置」页导入订阅链接或本地 YAML。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(activeProfile.name, style = MaterialTheme.typography.titleMedium)
                    val info = activeProfile.userInfo
                    if (info != null) {
                        SubscriptionUserInfoView(info)
                    } else {
                        Text(
                            "该订阅未返回流量配额响应头",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (appVersion.isNotBlank()) {
            Text(
                text = "v$appVersion",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(top = 4.dp, bottom = 8.dp)
            )
        } else {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    pendingDirectFallbackProfile?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDirectFallbackProfile = null },
            title = { Text("代理拉取订阅失败") },
            text = {
                Text(
                    "通过当前代理节点更新「${target.name}」失败。若改走物理网络直连，将向当前基站 / Wi-Fi 暴露订阅域名的 DNS 与 TLS SNI（路径与内容仍受 HTTPS 加密保护）。是否继续直连更新？",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDirectFallbackProfile = null
                    scope.launch { refreshActiveProfile(target, allowDirectFallback = true) }
                }) { Text("直连重试") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDirectFallbackProfile = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun ActiveUptimeText(connectedSinceEpochMs: Long?) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var elapsedMs by remember { mutableLongStateOf(0L) }

    // Single-process foreground service prevents Cached Freezer from stopping HomeScreen loops on screen-off,
    // so bind the 1s timer strictly to Lifecycle.State.STARTED.
    LaunchedEffect(lifecycleOwner, connectedSinceEpochMs) {
        if (connectedSinceEpochMs == null) {
            elapsedMs = 0L
            return@LaunchedEffect
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                elapsedMs = System.currentTimeMillis() - connectedSinceEpochMs
                delay(1000L)
            }
        }
    }

    Text(
        formatDuration(elapsedMs),
        style = MaterialTheme.typography.titleMedium
    )
}

@Composable
private fun LiveTrafficCard(
    apiClient: MihomoApiClient,
    isActive: Boolean,
    controllerPort: Int
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var traffic by remember { mutableStateOf(TrafficSample(0L, 0L, 0L, 0L)) }

    LaunchedEffect(lifecycleOwner, isActive, controllerPort) {
        if (!isActive || controllerPort <= 0) {
            traffic = TrafficSample(0L, 0L, 0L, 0L)
            return@LaunchedEffect
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            apiClient.trafficFlow()
                .mapNotNull(MihomoApiClient::parseTrafficSample)
                .flowOn(Dispatchers.Default)
                .catch { /* Ignore transient disconnect when core stops */ }
                .collect { traffic = it }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("下行速率", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (isActive) formatRate(traffic.downBps) else "0 B/s",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    "累计 ${formatBytes(traffic.downTotalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("上行速率", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (isActive) formatRate(traffic.upBps) else "0 B/s",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    "累计 ${formatBytes(traffic.upTotalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
