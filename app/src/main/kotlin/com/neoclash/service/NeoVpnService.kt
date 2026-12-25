package com.neoclash.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.neoclash.NeoClashApp
import com.neoclash.R
import com.neoclash.core.CoreController
import com.neoclash.core.VpnState
import com.neoclash.data.PerAppMode
import com.neoclash.data.UserSettings
import com.neoclash.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.net.InetAddress

class NeoVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var coreController: CoreController
    private lateinit var networkTracker: PhysicalNetworkTracker

    override fun onCreate() {
        super.onCreate()
        val app = application as NeoClashApp
        coreController = app.coreController
        networkTracker = PhysicalNetworkTracker(this) { network, dnsServers, privateDns ->
            coreController.onPhysicalNetworkChanged(dnsServers, privateDns)
            val st = coreController.status.value.state
            // Allow binding during STARTING so the initial synchronous seed inside onActivated takes effect.
            if (st == VpnState.ACTIVE || st == VpnState.STARTING) {
                setUnderlyingNetworks(network?.let { arrayOf(it) })
            }
        }
        coreController.attachVpnProtector(
            owner = this,
            protectFd = { fd -> protect(fd) },
            protectSocket = { socket -> protect(socket) }
        )
        coreController.attachPhysicalNetworkProvider(this) { networkTracker.currentPrimaryNetwork() }
        coreController.attachServiceStopHandler {
            stopSelfCleanly()
        }
        NeoVpnService.ensureNotificationChannel(this)
        // Keep the foreground notification synced across start, hot reload, and background auto-refresh.
        serviceScope.launch {
            coreController.status
                .map { it.state to it.activeProfileName }
                .distinctUntilChanged()
                .collect { (state, profileName) ->
                    if (state == VpnState.ACTIVE) {
                        updateNotificationForActive(profileName)
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must promote immediately on the first line to satisfy Android 14+ foreground timeout rules
        // before dispatching heavy config parsing onto Dispatchers.IO.
        val current = coreController.status.value
        val initialText = when {
            intent?.action == ACTION_STOP -> "正在断开代理..."
            current.state == VpnState.ACTIVE -> "运行中 · ${current.activeProfileName ?: "已连接"}"
            else -> "正在启动代理..."
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildStatusNotification(initialText),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )

        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    coreController.stopAndTeardown()
                    // Also tear down if state was already STOPPED to avoid leaving a ghost foreground notification.
                    if (coreController.status.value.state == VpnState.STOPPED) {
                        stopSelfCleanly()
                    }
                }
            }
            ACTION_RELOAD -> {
                serviceScope.launch {
                    coreController.reload(
                        establishTun = { settings -> establishTunInterface(settings) },
                        onTunRebuilt = { updateNotificationForActive(coreController.status.value.activeProfileName) }
                    )
                    if (coreController.status.value.state == VpnState.ACTIVE) {
                        updateNotificationForActive(coreController.status.value.activeProfileName)
                    } else if (coreController.status.value.state == VpnState.STOPPED) {
                        stopSelfCleanly()
                    }
                }
            }
            else -> {
                serviceScope.launch {
                    coreController.startInService(
                        establishTun = { settings -> establishTunInterface(settings) },
                        onPrepareNetwork = { networkTracker.start() },
                        onActivated = {
                            setUnderlyingNetworks(networkTracker.currentPrimaryNetwork()?.let { arrayOf(it) })
                            updateNotificationForActive(coreController.status.value.activeProfileName)
                        },
                        onFailureCleanup = {
                            networkTracker.stop()
                            stopSelfCleanly()
                        }
                    )
                    val after = coreController.status.value
                    if (after.state == VpnState.ACTIVE) {
                        updateNotificationForActive(after.activeProfileName)
                    } else if (after.state == VpnState.STOPPED) {
                        stopSelfCleanly()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        coreController.requestStop()
        super.onRevoke()
    }

    override fun onDestroy() {
        networkTracker.stop()
        coreController.detachVpnProtector(this)
        coreController.detachPhysicalNetworkProvider(this)
        coreController.attachServiceStopHandler(null)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun establishTunInterface(settings: UserSettings): ParcelFileDescriptor {
        val builder = Builder()
            .setSession("NeoClash")
            .setMtu(settings.tunMtu)
            .addAddress("198.18.0.1", 30)
            // Route system DNS queries into tun0 so mihomo dns-hijack / fake-ip receives them.
            .addDnsServer("198.18.0.2")
            .addRoute("0.0.0.0", 0)
            .setMetered(false)

        // Exclude multicast (casting/mDNS) and RFC1918 LAN ranges only when bypassLan is enabled so
        // untrusted public Wi-Fi users can strictly contain LAN/multicast traffic inside the tunnel.
        // Loopback (127.0.0.0/8, ::1/128) and 255.255.255.255 are inherently excluded by Android
        // and rejected by VpnService.check() with IllegalArgumentException("Bad address").
        if (settings.bypassLan) {
            val ipv4Excludes = listOf(
                "224.0.0.0" to 4,
                "10.0.0.0" to 8,
                "100.64.0.0" to 10,
                "169.254.0.0" to 16,
                "172.16.0.0" to 12,
                "192.168.0.0" to 16
            )
            for ((addr, prefix) in ipv4Excludes) {
                builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefix))
            }
        }

        // Always capture ::/0 into tun0 even when IPv6 is disabled so dual-stack 5G networks never leak
        // direct IPv6 traffic outside the tunnel; the core fast-rejects ::/0 when enableIpv6 is false.
        builder.addAddress("fdfe:dcba:9876::1", 126)
        builder.addRoute("::", 0)
        if (settings.enableIpv6) {
            builder.addDnsServer("fdfe:dcba:9876::2")
        }
        if (settings.bypassLan) {
            builder.excludeRoute(IpPrefix(InetAddress.getByName("ff00::"), 8))
            builder.excludeRoute(IpPrefix(InetAddress.getByName("fc00::"), 7))
            builder.excludeRoute(IpPrefix(InetAddress.getByName("fe80::"), 10))
        }

        applyPerAppPolicy(builder, settings)
        return builder.establish()
            ?: error("VpnService.establish() 返回空句柄，请检查系统 VPN 权限")
    }

    private fun applyPerAppPolicy(builder: Builder, settings: UserSettings) {
        when (settings.perAppMode) {
            PerAppMode.OFF -> {
                // Rely on VpnService.protect(fd) for NeoClash's own outbound sockets so Android
                // Lockdown VPN ("block connections without VPN") stays compatible without self-loopback.
            }
            PerAppMode.BLACKLIST -> {
                for (pkg in settings.perAppPackages) {
                    if (pkg != packageName) {
                        runCatching { builder.addDisallowedApplication(pkg) }
                    }
                }
            }
            PerAppMode.WHITELIST -> {
                val candidates = settings.perAppPackages.filter { it != packageName }
                require(candidates.isNotEmpty()) {
                    "分应用白名单为空，请先勾选至少 1 个应用或关闭分应用代理"
                }
                var added = false
                for (pkg in candidates) {
                    runCatching {
                        builder.addAllowedApplication(pkg)
                        added = true
                    }
                }
                // Refuse to fall back to global proxying if every whitelisted app was uninstalled.
                check(added) {
                    "白名单内选中的应用均已卸载，已中止连接以防流量全局走代理"
                }
            }
        }
    }

    private fun updateNotificationForActive(profileName: String?) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildStatusNotification("运行中 · ${profileName ?: "已连接"}"))
    }

    private fun stopSelfCleanly() {
        networkTracker.stop()
        coreController.detachVpnProtector(this)
        coreController.detachPhysicalNetworkProvider(this)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildStatusNotification(contentText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NeoVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_shield)
            .setContentTitle("NeoClash")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "断开", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.neoclash.vpn.START"
        const val ACTION_STOP = "com.neoclash.vpn.STOP"
        const val ACTION_RELOAD = "com.neoclash.vpn.RELOAD"

        const val CHANNEL_ID = "neoclash_vpn_status"
        private const val NOTIFICATION_ID = 1001

        fun ensureNotificationChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            // IMPORTANCE_MIN keeps the foreground service compliant without cluttering the status bar.
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NeoClash VPN 状态",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }

        fun start(context: Context) {
            val intent = Intent(context, NeoVpnService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun reload(context: Context) {
            val intent = Intent(context, NeoVpnService::class.java).setAction(ACTION_RELOAD)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
