package com.neoclash.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.DrawableRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.neoclash.NeoClashApp
import com.neoclash.R
import com.neoclash.core.LogEntry
import com.neoclash.core.LogRingBuffer
import com.neoclash.core.ProxiesSnapshot
import com.neoclash.ui.home.HomeScreen
import com.neoclash.ui.monitor.MonitorScreen
import com.neoclash.ui.profiles.ProfilesScreen
import com.neoclash.ui.proxies.ProxiesScreen

/**
 * Activity-scoped session state preserved across bottom-tab switches without retaining
 * UI caches in RAM once MainActivity is closed.
 */
class MainSessionViewModel : ViewModel() {
    var proxiesSnapshot by mutableStateOf(ProxiesSnapshot(emptyList(), emptyMap()))
    var proxiesLoadedKey by mutableStateOf<String?>(null)
    var selectedProxyGroupIndex by mutableStateOf(0)
    var hasPendingOfflineSelection by mutableStateOf(false)

    var monitorSubTab by mutableStateOf(0)
    var logLevel by mutableStateOf("info")
    val logRingBuffer = LogRingBuffer(maxSize = 500)
    var logEntries by mutableStateOf<List<LogEntry>>(emptyList())
}

private enum class NeoTab(val label: String, @DrawableRes val iconRes: Int) {
    HOME("主页", R.drawable.ic_nav_home),
    PROXIES("节点", R.drawable.ic_nav_proxies),
    PROFILES("配置", R.drawable.ic_nav_profiles),
    MONITOR("监控", R.drawable.ic_nav_monitor)
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as NeoClashApp
        setContent {
            val colorScheme = if (isSystemInDarkTheme()) {
                dynamicDarkColorScheme(this)
            } else {
                dynamicLightColorScheme(this)
            }
            MaterialTheme(colorScheme = colorScheme) {
                NeoClashMainScaffold(app = app)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NeoClashMainScaffold(
    app: NeoClashApp,
    sessionVm: MainSessionViewModel = viewModel()
) {
    var currentTab by rememberSaveable { mutableStateOf(NeoTab.HOME) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("NeoClash") })
        },
        bottomBar = {
            NavigationBar {
                NeoTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = currentTab == tab,
                        onClick = { currentTab = tab },
                        icon = {
                            Icon(
                                painter = painterResource(id = tab.iconRes),
                                contentDescription = tab.label
                            )
                        },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { padding ->
        val contentModifier = Modifier.padding(padding)
        when (currentTab) {
            NeoTab.HOME -> HomeScreen(
                app = app,
                onNavigateToProfiles = { currentTab = NeoTab.PROFILES },
                modifier = contentModifier
            )
            NeoTab.PROXIES -> ProxiesScreen(
                app = app,
                sessionVm = sessionVm,
                modifier = contentModifier
            )
            NeoTab.PROFILES -> ProfilesScreen(app = app, modifier = contentModifier)
            NeoTab.MONITOR -> MonitorScreen(
                app = app,
                sessionVm = sessionVm,
                modifier = contentModifier
            )
        }
    }
}
