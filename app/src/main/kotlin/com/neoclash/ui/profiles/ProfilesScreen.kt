package com.neoclash.ui.profiles

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neoclash.NeoClashApp
import com.neoclash.core.VpnState
import com.neoclash.data.BackupManager
import com.neoclash.data.PerAppMode
import com.neoclash.data.ProfileRepository
import com.neoclash.data.ProxyFetchFailedException
import com.neoclash.data.TunStack
import com.neoclash.data.UserSettings
import com.neoclash.service.NeoVpnService
import com.neoclash.ui.common.SubscriptionUserInfoView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesScreen(
    app: NeoClashApp,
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

    data class DirectFallbackRequest(
        val name: String,
        val url: String,
        val existingId: String?,
        val isActive: Boolean,
        val activateOnSave: Boolean
    )

    val lifecycleOwner = LocalLifecycleOwner.current
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    val isBusy = busyMessage != null
    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var vpnNotifVisible by remember { mutableStateOf(isVpnNotificationVisible(context)) }
    var pendingDirectFallback by remember { mutableStateOf<DirectFallbackRequest?>(null) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryExempt = isIgnoringBatteryOptimizations(context)
                vpnNotifVisible = isVpnNotificationVisible(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var showAddUrlDialog by remember { mutableStateOf(false) }
    var showImportYamlDialog by remember { mutableStateOf(false) }
    var showRulesDialog by remember { mutableStateOf(false) }
    var showTunDialog by remember { mutableStateOf(false) }
    var showPerAppDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showExportPasswordDialog by remember { mutableStateOf(false) }
    var pendingExportRedacted by remember { mutableStateOf(true) }
    var pendingExportRedactPackages by remember { mutableStateOf(true) }
    var pendingExportPassphrase by remember { mutableStateOf("") }
    var pendingEncryptedImportJson by remember { mutableStateOf<String?>(null) }
    var showBroadcastToken by remember { mutableStateOf(false) }

    val batteryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        batteryExempt = isIgnoringBatteryOptimizations(context)
    }

    val notifSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        vpnNotifVisible = isVpnNotificationVisible(context)
    }

    fun openVpnNotificationChannelSettings() {
        NeoVpnService.ensureNotificationChannel(context)
        val channelIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, NeoVpnService.CHANNEL_ID)
        }
        val fallbackIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
        val target = if (channelIntent.resolveActivity(context.packageManager) != null) {
            channelIntent
        } else {
            fallbackIntent
        }
        notifSettingsLauncher.launch(target)
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        vpnNotifVisible = isVpnNotificationVisible(context)
        if (!vpnNotifVisible) {
            openVpnNotificationChannelSettings()
        }
    }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val exportPass = pendingExportPassphrase
        pendingExportPassphrase = ""
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyMessage = "正在导出备份..."
            runCatching {
                val jsonText = withContext(Dispatchers.IO) {
                    BackupManager.exportToJson(
                        profiles = profiles,
                        settings = settings,
                        redactUrls = pendingExportRedacted,
                        redactPackages = if (pendingExportRedacted) pendingExportRedactPackages else false,
                        passphrase = if (pendingExportRedacted) null else exportPass,
                        rawYamlLoader = { id ->
                            app.profileRepository.getYamlFile(id).takeIf { it.exists() }?.readText()
                        }
                    )
                }
                BackupManager.writeToUri(context, uri, jsonText)
                statusBanner = if (pendingExportRedacted) "已导出脱敏配置备份" else "已导出 AES-256-GCM 加密完整备份"
            }.onFailure { statusBanner = "导出失败: ${it.message}" }
            busyMessage = null
        }
    }

    suspend fun performBackupImport(raw: String, passphrase: String? = null) {
        busyMessage = "正在导入备份并恢复订阅..."
        runCatching {
            val summary = BackupManager.importBackup(
                rawJson = raw,
                preferences = app.preferences,
                profileRepository = app.profileRepository,
                useLocalProxy = coreStatus.state == VpnState.ACTIVE,
                mixedPort = coreStatus.mixedPort,
                proxySecret = app.coreController.proxySecret,
                passphrase = passphrase
            )
            if (coreStatus.state == VpnState.ACTIVE) {
                NeoVpnService.reload(context)
            }
            statusBanner = buildString {
                append("配置已恢复")
                if (!summary.redacted) {
                    append("（导入配置 ${summary.importedProfiles} 个")
                    if (summary.failedProfiles > 0) append("，失败 ${summary.failedProfiles} 个")
                    append("）")
                }
            }
        }.onFailure { statusBanner = "导入失败: ${it.message}" }
        busyMessage = null
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val raw = BackupManager.readFromUri(context, uri)
                if (BackupManager.parseAndCheckEncrypted(raw)) {
                    pendingEncryptedImportJson = raw
                } else {
                    performBackupImport(raw)
                }
            }.onFailure { statusBanner = "导入失败: ${it.message}" }
        }
    }

    fun reloadIfActive() {
        if (coreStatus.state == VpnState.ACTIVE) {
            NeoVpnService.reload(context)
        }
    }

    suspend fun fetchProfileWithConsent(
        req: DirectFallbackRequest,
        allowDirectFallback: Boolean
    ) {
        busyMessage = if (req.existingId != null) "正在更新「${req.name}」..." else "正在拉取订阅配置..."
        try {
            val saved = app.profileRepository.fetchAndSaveProfile(
                name = req.name,
                url = req.url,
                existingId = req.existingId,
                useLocalProxy = coreStatus.state == VpnState.ACTIVE,
                mixedPort = coreStatus.mixedPort,
                proxySecret = app.coreController.proxySecret,
                allowDirectFallback = allowDirectFallback
            )
            if (req.activateOnSave) {
                app.preferences.setActiveProfileId(saved.id)
                reloadIfActive()
                statusBanner = "已添加并激活「${saved.name}」"
            } else {
                if (req.isActive && coreStatus.state == VpnState.ACTIVE) {
                    reloadIfActive()
                } else {
                    app.proxySnapshotStore.clearProfileCache(saved.id)
                }
                statusBanner = "已更新「${saved.name}」"
            }
        } catch (_: ProxyFetchFailedException) {
            pendingDirectFallback = req
        } catch (t: Throwable) {
            statusBanner = t.message
        } finally {
            busyMessage = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        busyMessage?.let { msg ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        statusBanner?.let { msg ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { statusBanner = null }) { Text("关闭") }
                }
            }
        }

        // 1. Subscription management
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("订阅管理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                if (profiles.isEmpty()) {
                    Text(
                        "暂无订阅，点击下方添加 URL 或本地 YAML。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    profiles.forEach { profile ->
                        val isActive = profile.id == settings.activeProfileId ||
                            (settings.activeProfileId == null && profile == profiles.firstOrNull())
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    scope.launch {
                                        app.preferences.setActiveProfileId(profile.id)
                                        reloadIfActive()
                                    }
                                }
                                .padding(vertical = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isActive,
                                    onClick = {
                                        scope.launch {
                                            app.preferences.setActiveProfileId(profile.id)
                                            reloadIfActive()
                                        }
                                    }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(profile.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        ProfileRepository.maskSubscriptionUrl(profile.url),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (profile.url.isNotBlank()) {
                                    TextButton(
                                        enabled = !isBusy,
                                        onClick = {
                                            scope.launch {
                                                fetchProfileWithConsent(
                                                    DirectFallbackRequest(
                                                        name = profile.name,
                                                        url = profile.url,
                                                        existingId = profile.id,
                                                        isActive = isActive,
                                                        activateOnSave = false
                                                    ),
                                                    allowDirectFallback = false
                                                )
                                            }
                                        }
                                    ) { Text("更新") }
                                }
                                TextButton(
                                    enabled = !isBusy,
                                    onClick = {
                                        scope.launch {
                                            val remaining = profiles.filterNot { it.id == profile.id }
                                            app.profileRepository.deleteProfile(profile.id)
                                            app.proxySnapshotStore.clearProfileCache(profile.id)
                                            if (isActive) {
                                                val fallbackId = remaining.firstOrNull()?.id
                                                app.preferences.setActiveProfileId(fallbackId)
                                                if (coreStatus.state == VpnState.ACTIVE) {
                                                    if (fallbackId == null) {
                                                        app.coreController.requestStop()
                                                    } else {
                                                        NeoVpnService.reload(context)
                                                    }
                                                }
                                            }
                                            statusBanner = "已删除「${profile.name}」"
                                        }
                                    }
                                ) { Text("删除") }
                            }
                            profile.userInfo?.let { info ->
                                SubscriptionUserInfoView(
                                    info = info,
                                    modifier = Modifier.padding(start = 48.dp, top = 2.dp)
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !isBusy, onClick = { showAddUrlDialog = true }) { Text("添加 URL 订阅") }
                    OutlinedButton(enabled = !isBusy, onClick = { showImportYamlDialog = true }) { Text("导入 YAML") }
                }

                SettingSwitchRow(
                    title = "连接时自动静默更新（间隔 > 24h）",
                    checked = settings.autoUpdateOnConnect,
                    onCheckedChange = { enabled ->
                        scope.launch { app.preferences.setAutoUpdateOnConnect(enabled) }
                    }
                )
            }
        }

        // 2. Structured overrides
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("结构化覆写", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                SettingSwitchRow(
                    title = "国内与私有地址强制直连",
                    checked = settings.customDomesticDirect,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            app.preferences.updateRuleSettings(enabled, settings.prependRules, settings.ruleProviderMirror)
                            reloadIfActive()
                        }
                    }
                )
                SettingSwitchRow(
                    title = "DNS 覆写 (精简 DoH + Fake-IP)",
                    checked = settings.enableDnsOverride,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            app.preferences.updateDnsSettings(enabled, settings.appendSystemDns)
                            reloadIfActive()
                        }
                    }
                )
                SettingSwitchRow(
                    title = "追加当前物理网络系统 DNS",
                    checked = settings.appendSystemDns,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            app.preferences.updateDnsSettings(settings.enableDnsOverride, enabled)
                            reloadIfActive()
                        }
                    }
                )
                SettingSwitchRow(
                    title = "统一延迟测速 (Unified Delay)",
                    checked = settings.unifiedDelay,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            app.preferences.setUnifiedDelay(enabled)
                            reloadIfActive()
                        }
                    }
                )
                SettingSwitchRow(
                    title = "强制节点 TLS 证书校验（防中间人劫持）",
                    checked = settings.enforceTlsVerify,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            app.preferences.setEnforceTlsVerify(enabled)
                            reloadIfActive()
                        }
                    }
                )
                if (insecureNodeCount > 0) {
                    Text(
                        text = if (settings.enforceTlsVerify) {
                            "当前订阅有 $insecureNodeCount 个节点跳过证书校验，开启强制校验可能导致连接与测速失败"
                        } else {
                            "当前订阅有 $insecureNodeCount 个节点跳过证书校验（已放行），公共 Wi-Fi 下存在中间人风险"
                        },
                        color = if (settings.enforceTlsVerify) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { showRulesDialog = true }.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("自定义前置规则与镜像源", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "已配置 ${settings.prependRules.size} 条前置规则",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("编辑", color = MaterialTheme.colorScheme.primary)
                }

                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { showTunDialog = true }.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("TUN 网卡参数", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${settings.tunStack.label} · MTU ${settings.tunMtu} · IPv6 ${if (settings.enableIpv6) "开" else "关"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("修改", color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        // 3. Per-App Proxy
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showPerAppDialog = true }
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("分应用代理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    val summary = when (settings.perAppMode) {
                        PerAppMode.OFF -> "未启用（全部应用走代理分流）"
                        PerAppMode.BLACKLIST -> "黑名单模式 · 绕过 ${settings.perAppPackages.size} 个应用"
                        PerAppMode.WHITELIST -> "白名单模式 · 仅代理 ${settings.perAppPackages.size} 个应用"
                    }
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text("选择应用", color = MaterialTheme.colorScheme.primary)
            }
        }

        // 4. SAF Backup & Restore
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("配置备份与迁移 (SAF JSON)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "支持导出或恢复覆写规则、TUN 参数、分应用名单及可选订阅链接。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = !isBusy,
                        onClick = { showExportDialog = true }
                    ) { Text("导出备份", maxLines = 1) }
                    Button(
                        modifier = Modifier.weight(1f),
                        enabled = !isBusy,
                        onClick = {
                            importBackupLauncher.launch(arrayOf("application/json", "*/*"))
                        }
                    ) { Text("导入备份", maxLines = 1) }
                }
            }
        }

        // 5. One UI Automation & System
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("One UI 自动化与系统集成", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    if (batteryExempt) "电池优化：已设为「不受限制」"
                    else "电池优化：尚未设为「不受限制」（建议开启以保障锁屏 Routine 静默拉起）",
                    style = MaterialTheme.typography.bodySmall
                )
                if (!batteryExempt) {
                    OutlinedButton(onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        batteryLauncher.launch(intent)
                    }) { Text("设为不受限制") }
                }
                Text(
                    "One UI 模式和日常程序：如果「Wi-Fi 已连接 家庭网络」→ 那么「打开应用或执行操作：NeoClash · 断开代理」，并开启「日常程序结束时撤消操作」。已通过 VpnService.protect(fd) 兼容系统「始终开启的 VPN + 阻止未通过 VPN 的连接」模式。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                SettingSwitchRow(
                    title = "常驻状态通知",
                    checked = vpnNotifVisible,
                    onCheckedChange = { wantVisible ->
                        if (wantVisible && ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            openVpnNotificationChannelSettings()
                        }
                    }
                )
                Text(
                    "系统要求 VPN 维持前台保活；在系统渠道页关闭「NeoClash VPN 状态」即可彻底隐藏通知且不掉线。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SettingSwitchRow(
                    title = "开机自动恢复代理",
                    checked = settings.bootAutoResume,
                    onCheckedChange = { enabled ->
                        scope.launch { app.preferences.setBootAutoResume(enabled) }
                    }
                )
                SettingSwitchRow(
                    title = "启用本地鉴权广播 (ADB/Tasker)",
                    checked = settings.externalBroadcastEnabled,
                    onCheckedChange = { enabled ->
                        scope.launch { app.preferences.setExternalBroadcastEnabled(enabled) }
                    }
                )
                if (settings.externalBroadcastEnabled && settings.externalBroadcastToken.isNotBlank()) {
                    Text(
                        if (showBroadcastToken) "Token: ${settings.externalBroadcastToken}" else "Token: ••••••••••••••••",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "安全提示：Tasker/ADB 发送广播必须指定显式组件 -n com.neoclash/.service.AutomationReceiver，切勿发送隐式广播以防同机应用截获 Token。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { showBroadcastToken = !showBroadcastToken }) {
                            Text(if (showBroadcastToken) "隐藏" else "显示")
                        }
                        OutlinedButton(onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            val clip = ClipData.newPlainText("NeoClash Token", settings.externalBroadcastToken).apply {
                                description.extras = PersistableBundle().apply {
                                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                }
                            }
                            cm.setPrimaryClip(clip)
                            statusBanner = "已复制 Token（已标记敏感内容）"
                        }) { Text("复制 Token") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                app.preferences.regenerateBroadcastToken()
                                statusBanner = "已重置广播 Token"
                            }
                        }) { Text("重置") }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }

    if (showAddUrlDialog) {
        AddUrlProfileDialog(
            onDismiss = { showAddUrlDialog = false },
            onConfirm = { name, url ->
                showAddUrlDialog = false
                scope.launch {
                    fetchProfileWithConsent(
                        DirectFallbackRequest(
                            name = name,
                            url = url,
                            existingId = null,
                            isActive = false,
                            activateOnSave = true
                        ),
                        allowDirectFallback = false
                    )
                }
            }
        )
    }

    pendingDirectFallback?.let { req ->
        AlertDialog(
            onDismissRequest = { pendingDirectFallback = null },
            title = { Text("代理拉取订阅失败") },
            text = {
                Text(
                    "通过当前代理节点拉取订阅失败。若改走物理网络直连，将向当前基站 / Wi-Fi 暴露订阅域名的 DNS 与 TLS SNI（路径与内容仍受 HTTPS 加密保护）。是否继续直连重试？",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDirectFallback = null
                    scope.launch { fetchProfileWithConsent(req, allowDirectFallback = true) }
                }) { Text("直连重试") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDirectFallback = null }) { Text("取消") }
            }
        )
    }

    if (showImportYamlDialog) {
        ImportRawYamlDialog(
            onDismiss = { showImportYamlDialog = false },
            onConfirm = { name, yamlText ->
                showImportYamlDialog = false
                scope.launch {
                    runCatching {
                        val saved = app.profileRepository.importRawYaml(name, yamlText)
                        app.preferences.setActiveProfileId(saved.id)
                        reloadIfActive()
                        statusBanner = "已导入「${saved.name}」"
                    }.onFailure { statusBanner = it.message }
                }
            }
        )
    }

    if (showRulesDialog) {
        PrependRulesDialog(
            initialRules = settings.prependRules,
            initialMirror = settings.ruleProviderMirror,
            onDismiss = { showRulesDialog = false },
            onSave = { rules, mirror ->
                showRulesDialog = false
                scope.launch {
                    app.preferences.updateRuleSettings(settings.customDomesticDirect, rules, mirror)
                    reloadIfActive()
                    statusBanner = "前置规则已保存"
                }
            }
        )
    }

    if (showTunDialog) {
        TunSettingsDialog(
            initialStack = settings.tunStack,
            initialMtu = settings.tunMtu,
            initialIpv6 = settings.enableIpv6,
            initialBypassLan = settings.bypassLan,
            onDismiss = { showTunDialog = false },
            onSave = { stack, mtu, ipv6, bypassLan ->
                showTunDialog = false
                scope.launch {
                    app.preferences.updateTunSettings(stack, mtu, ipv6, bypassLan)
                    reloadIfActive()
                    statusBanner = "TUN 参数已更新"
                }
            }
        )
    }

    if (showPerAppDialog) {
        PerAppProxyDialog(
            repository = app.appListRepository,
            initialMode = settings.perAppMode,
            initialPackages = settings.perAppPackages,
            onDismiss = { showPerAppDialog = false },
            onSave = { mode, packages ->
                showPerAppDialog = false
                scope.launch {
                    app.preferences.updatePerAppSettings(mode, packages)
                    reloadIfActive()
                    statusBanner = "分应用规则已更新"
                }
            }
        )
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text("选择导出方式") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "脱敏导出不含订阅 URL 与本地 YAML；完整导出将采用 PBKDF2 + AES-256-GCM 口令加密保存全部配置与订阅凭证。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { pendingExportRedactPackages = !pendingExportRedactPackages },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = pendingExportRedactPackages,
                            onCheckedChange = { pendingExportRedactPackages = it }
                        )
                        Text(
                            "脱敏导出同时抹除分应用包名（防画像暴露）",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            showExportDialog = false
                            pendingExportRedacted = true
                            exportBackupLauncher.launch("neoclash-backup-redacted.json")
                        }
                    ) { Text("脱敏导出（不含订阅凭证）") }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            showExportDialog = false
                            showExportPasswordDialog = true
                        }
                    ) { Text("加密完整导出（含 URL 与本地 YAML）") }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("取消") }
            }
        )
    }

    if (showExportPasswordDialog) {
        PassphraseDialog(
            title = "设置备份加密口令",
            description = "将使用 PBKDF2 + AES-256-GCM 加密完整备份。请牢记此口令（至少 6 位），遗失后无法恢复。",
            confirmLabel = "选择保存位置",
            requireMinLength = true,
            onDismiss = { showExportPasswordDialog = false },
            onConfirm = { pass ->
                showExportPasswordDialog = false
                pendingExportRedacted = false
                pendingExportPassphrase = pass
                exportBackupLauncher.launch("neoclash-backup-encrypted.json")
            }
        )
    }

    pendingEncryptedImportJson?.let { rawEncrypted ->
        PassphraseDialog(
            title = "输入备份解密口令",
            description = "检测到此备份已加密，请输入导出时设置的口令以解密恢复。",
            confirmLabel = "解密并导入",
            requireMinLength = false,
            onDismiss = { pendingEncryptedImportJson = null },
            onConfirm = { pass ->
                pendingEncryptedImportJson = null
                scope.launch { performBackupImport(rawEncrypted, passphrase = pass) }
            }
        )
    }
}

@Composable
private fun PassphraseDialog(
    title: String,
    description: String,
    confirmLabel: String,
    requireMinLength: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var passphrase by remember { mutableStateOf("") }
    val isValid = if (requireMinLength) passphrase.length >= 6 else passphrase.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("口令") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(enabled = isValid, onClick = { onConfirm(passphrase) }) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun SettingSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun AddUrlProfileDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加 URL 订阅") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("订阅链接 (仅支持 https://)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank(), onClick = { onConfirm(name, url) }) {
                Text("拉取并激活")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun ImportRawYamlDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var yaml by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入本地 YAML") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("配置名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = yaml,
                    onValueChange = { yaml = it },
                    label = { Text("YAML 内容") },
                    minLines = 5,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(enabled = yaml.isNotBlank(), onClick = { onConfirm(name, yaml) }) {
                Text("导入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun PrependRulesDialog(
    initialRules: List<String>,
    initialMirror: String,
    onDismiss: () -> Unit,
    onSave: (List<String>, String) -> Unit
) {
    var rulesText by remember { mutableStateOf(initialRules.joinToString("\n")) }
    var mirror by remember { mutableStateOf(initialMirror) }
    val mirrorTrimmed = mirror.trim()
    val mirrorValid = mirrorTrimmed.isEmpty() || mirrorTrimmed.startsWith("https://", ignoreCase = true)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义前置规则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = rulesText,
                    onValueChange = { rulesText = it },
                    label = { Text("每行一条 Clash 规则") },
                    placeholder = { Text("DOMAIN-SUFFIX,example.com,DIRECT") },
                    minLines = 5,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = mirror,
                    onValueChange = { mirror = it },
                    label = { Text("RuleProvider GitHub 镜像前缀（可选，仅 https://）") },
                    isError = !mirrorValid,
                    supportingText = if (!mirrorValid) {
                        { Text("镜像前缀必须使用 https://") }
                    } else {
                        null
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = mirrorValid,
                onClick = {
                    val list = rulesText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                    onSave(list, mirrorTrimmed)
                }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TunSettingsDialog(
    initialStack: TunStack,
    initialMtu: Int,
    initialIpv6: Boolean,
    initialBypassLan: Boolean,
    onDismiss: () -> Unit,
    onSave: (TunStack, Int, Boolean, Boolean) -> Unit
) {
    var stack by remember { mutableStateOf(initialStack) }
    var mtu by remember { mutableIntStateOf(initialMtu) }
    var ipv6 by remember { mutableStateOf(initialIpv6) }
    var bypassLan by remember { mutableStateOf(initialBypassLan) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("TUN 网卡参数") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("协议栈", style = MaterialTheme.typography.labelMedium)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    TunStack.entries.forEachIndexed { idx, entry ->
                        SegmentedButton(
                            selected = stack == entry,
                            onClick = { stack = entry },
                            shape = SegmentedButtonDefaults.itemShape(idx, TunStack.entries.size)
                        ) { Text(entry.label) }
                    }
                }
                Text("MTU", style = MaterialTheme.typography.labelMedium)
                val mtus = listOf(1500, 9000)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    mtus.forEachIndexed { idx, candidate ->
                        SegmentedButton(
                            selected = mtu == candidate,
                            onClick = { mtu = candidate },
                            shape = SegmentedButtonDefaults.itemShape(idx, mtus.size)
                        ) { Text(candidate.toString()) }
                    }
                }
                SettingSwitchRow("启用 IPv6 路由", ipv6) { ipv6 = it }
                SettingSwitchRow("旁路局域网与组播", bypassLan) { bypassLan = it }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(stack, mtu, ipv6, bypassLan) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(PowerManager::class.java)
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun isVpnNotificationVisible(context: Context): Boolean {
    val nm = context.getSystemService(NotificationManager::class.java)
    if (!nm.areNotificationsEnabled()) return false
    val channel = nm.getNotificationChannel(NeoVpnService.CHANNEL_ID)
    return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
}
