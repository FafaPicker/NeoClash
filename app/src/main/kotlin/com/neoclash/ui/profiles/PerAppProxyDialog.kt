package com.neoclash.ui.profiles

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.neoclash.data.AppIconMemoryCache
import com.neoclash.data.AppListRepository
import com.neoclash.data.InstalledAppInfo
import com.neoclash.data.PerAppMode
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PerAppProxyDialog(
    repository: AppListRepository,
    initialMode: PerAppMode,
    initialPackages: Set<String>,
    onDismiss: () -> Unit,
    onSave: (PerAppMode, Set<String>) -> Unit
) {
    val iconSizePx = with(LocalDensity.current) { 36.dp.roundToPx().coerceIn(72, 168) }
    val iconCache = remember(iconSizePx) { repository.createIconCache(maxEntries = 80, iconSizePx = iconSizePx) }
    DisposableEffect(iconCache) {
        onDispose { iconCache.clear() }
    }

    // Pin initial selections for stable sort order so rows never jump under the user's finger while checking items.
    val pinnedOnOpen = remember { initialPackages }
    var allApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var hasLoadedSystemApps by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(true) }
    var mode by remember { mutableStateOf(initialMode) }
    var selectedPackages by remember { mutableStateOf(initialPackages) }
    var query by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }

    LaunchedEffect(showSystemApps) {
        if (showSystemApps && hasLoadedSystemApps) return@LaunchedEffect
        if (!showSystemApps && allApps.isNotEmpty()) return@LaunchedEffect
        isLoading = true
        allApps = repository.loadInstalledApps(
            includeSystemApps = showSystemApps,
            pinnedPackages = pinnedOnOpen
        )
        if (showSystemApps) hasLoadedSystemApps = true
        isLoading = false
    }

    val installedPackageSet = remember(allApps) {
        allApps.mapTo(HashSet(allApps.size)) { it.packageName }
    }
    val validSelectedPackages = remember(installedPackageSet, selectedPackages, isLoading) {
        if (isLoading) selectedPackages else selectedPackages.filterTo(LinkedHashSet()) { it in installedPackageSet }
    }
    val canSave = !isLoading && (mode != PerAppMode.WHITELIST || validSelectedPackages.isNotEmpty())

    val filteredApps = remember(allApps, query, showSystemApps, pinnedOnOpen) {
        val q = query.trim().lowercase()
        allApps
            .asSequence()
            .filter { app ->
                val isPinned = app.packageName in pinnedOnOpen
                (showSystemApps || !app.isSystemApp || isPinned) &&
                    (q.isEmpty() || app.labelLower.contains(q) || app.packageLower.contains(q))
            }
            .sortedWith(
                compareByDescending<InstalledAppInfo> { it.packageName in pinnedOnOpen }
                    .thenBy { it.labelLower }
            )
            .toList()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text("分应用代理 (${validSelectedPackages.size})") },
                        navigationIcon = {
                            TextButton(onClick = onDismiss) { Text("取消") }
                        },
                        actions = {
                            TextButton(
                                enabled = canSave,
                                onClick = { onSave(mode, validSelectedPackages) }
                            ) {
                                Text("保存")
                            }
                        }
                    )
                }
            ) { padding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val modes = listOf(
                        PerAppMode.OFF to "关闭",
                        PerAppMode.BLACKLIST to "绕过选中",
                        PerAppMode.WHITELIST to "仅代理选中"
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        modes.forEachIndexed { idx, (entry, label) ->
                            SegmentedButton(
                                selected = mode == entry,
                                onClick = { mode = entry },
                                shape = SegmentedButtonDefaults.itemShape(idx, modes.size)
                            ) {
                                Text(label, maxLines = 1)
                            }
                        }
                    }

                    if (mode == PerAppMode.WHITELIST) {
                        val isEmptySelection = !isLoading && validSelectedPackages.isEmpty()
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isEmptySelection) {
                                    MaterialTheme.colorScheme.errorContainer
                                } else {
                                    MaterialTheme.colorScheme.secondaryContainer
                                }
                            )
                        ) {
                            Text(
                                text = if (isEmptySelection) {
                                    "白名单模式至少需要勾选 1 个已安装应用才能保存（若日后所选应用全部卸载，代理将自动中止启动以防流量全局走代理）。"
                                } else {
                                    "白名单说明：仅已勾选的应用流量会进入 NeoClash 代理，其余应用全部直连。若日后所选应用全部被卸载，代理将中止启动以防流量意外全局走代理。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isEmptySelection) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }

                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("搜索应用名或包名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("显示系统应用", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = showSystemApps,
                            onCheckedChange = { showSystemApps = it }
                        )
                    }

                    if (isLoading) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            items(filteredApps, key = { it.packageName }) { appInfo ->
                                val checked = appInfo.packageName in selectedPackages
                                AppPackageRow(
                                    appInfo = appInfo,
                                    checked = checked,
                                    iconCache = iconCache,
                                    onToggle = {
                                        selectedPackages = if (checked) {
                                            selectedPackages - appInfo.packageName
                                        } else {
                                            selectedPackages + appInfo.packageName
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppPackageRow(
    appInfo: InstalledAppInfo,
    checked: Boolean,
    iconCache: AppIconMemoryCache,
    onToggle: () -> Unit
) {
    val icon by produceState<ImageBitmap?>(
        initialValue = iconCache.getCached(appInfo.packageName),
        key1 = appInfo.packageName
    ) {
        if (value == null) {
            // Brief settle delay skips decoding icons for rows flung past during fast 120Hz scrolling.
            delay(25L)
            value = iconCache.loadIcon(appInfo.packageName)
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Image(
                bitmap = icon!!,
                contentDescription = null,
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                appInfo.label,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                appInfo.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
    }
}
