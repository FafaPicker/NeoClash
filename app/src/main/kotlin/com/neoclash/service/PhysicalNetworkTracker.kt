package com.neoclash.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.neoclash.go.neoclashcore.Neoclashcore
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

class PhysicalNetworkTracker(
    context: Context,
    private val onPrimaryNetworkChanged: (Network?, List<String>, Boolean) -> Unit
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val trackedNetworks = ConcurrentHashMap<Network, NetworkState>()
    private val evaluator = PrimaryNetworkChangeEvaluator<Network>()

    @Volatile
    private var registered = false

    @Volatile
    private var currentPrimary: Network? = null

    private data class NetworkState(
        val capabilities: NetworkCapabilities,
        val linkProperties: LinkProperties?
    )

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = cm.getNetworkCapabilities(network) ?: return
            val lp = cm.getLinkProperties(network)
            trackedNetworks[network] = NetworkState(caps, lp)
            reevaluatePrimary(resetOnSwitch = true)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val prev = trackedNetworks[network]
            trackedNetworks[network] = NetworkState(networkCapabilities, prev?.linkProperties ?: cm.getLinkProperties(network))
            reevaluatePrimary(resetOnSwitch = true)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val prev = trackedNetworks[network]
            val caps = prev?.capabilities ?: cm.getNetworkCapabilities(network) ?: return
            trackedNetworks[network] = NetworkState(caps, linkProperties)
            reevaluatePrimary(resetOnSwitch = false)
        }

        override fun onLost(network: Network) {
            trackedNetworks.remove(network)
            reevaluatePrimary(resetOnSwitch = true)
        }
    }

    fun start() {
        if (registered) return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        cm.registerNetworkCallback(req, callback)
        registered = true

        // Seed initial state synchronously if an active non-VPN physical network exists.
        cm.activeNetwork?.let { active ->
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                trackedNetworks[active] = NetworkState(caps, cm.getLinkProperties(active))
                reevaluatePrimary(resetOnSwitch = false)
            }
        }
    }

    fun stop() {
        if (!registered) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        trackedNetworks.clear()
        synchronized(evaluator) { evaluator.reset() }
        currentPrimary = null
        registered = false
    }

    fun currentPrimaryNetwork(): Network? = currentPrimary

    private fun reevaluatePrimary(resetOnSwitch: Boolean) {
        val candidate = selectBestNetwork()
        val state = candidate?.let { trackedNetworks[it] }
        val dnsList = extractPublicIpDns(state?.linkProperties?.dnsServers.orEmpty())
        val privateDnsActive = state?.linkProperties?.isPrivateDnsActive == true

        val decision = synchronized(evaluator) {
            evaluator.evaluate(
                candidate = candidate,
                dnsList = dnsList,
                privateDnsActive = privateDnsActive,
                allowResetOnSwitch = resetOnSwitch
            )
        }
        currentPrimary = candidate
        if (decision.shouldNotify) {
            onPrimaryNetworkChanged(candidate, dnsList, privateDnsActive)
        }

        if (decision.shouldResetConnections) {
            // Drop stale sockets bound to the previous interface IP (e.g. Wi-Fi -> gap -> 5G) so QUIC/TCP
            // recovers immediately instead of hanging until timeout.
            Neoclashcore.resetConnections()
        }
    }

    private fun selectBestNetwork(): Network? {
        val snapshot = trackedNetworks.entries.toList()
        if (snapshot.isEmpty()) return null
        val priorities = LinkedHashMap<Network, Int>(snapshot.size)
        val validated = HashSet<Network>()
        for ((network, st) in snapshot) {
            priorities[network] = transportPriority(st.capabilities)
            if (st.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                validated += network
            }
        }
        return selectBestCandidate(
            entries = priorities,
            validatedKeys = validated,
            osDefault = cm.activeNetwork,
            previousPrimary = currentPrimary,
            handleOf = { it.networkHandle }
        )
    }

    private fun transportPriority(caps: NetworkCapabilities): Int = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
        else -> 0
    }

    internal data class ObservationSnapshot<T>(
        val network: T?,
        val dnsList: List<String>,
        val privateDnsActive: Boolean
    )

    internal data class EvaluationDecision(
        val shouldNotify: Boolean,
        val shouldResetConnections: Boolean
    )

    /**
     * Tracks the last non-null physical network independently of transient null gaps during Wi-Fi -> 5G
     * handoffs, and suppresses duplicate callbacks triggered by RSSI/bandwidth fluctuations.
     */
    internal class PrimaryNetworkChangeEvaluator<T> {
        private var lastActivePrimary: T? = null
        private var lastEmitted: ObservationSnapshot<T>? = null

        fun evaluate(
            candidate: T?,
            dnsList: List<String>,
            privateDnsActive: Boolean,
            allowResetOnSwitch: Boolean
        ): EvaluationDecision {
            val previousActive = lastActivePrimary
            val switched = candidate != null && previousActive != null && candidate != previousActive
            if (candidate != null) {
                lastActivePrimary = candidate
            }
            val nextSnapshot = ObservationSnapshot(candidate, dnsList, privateDnsActive)
            val shouldNotify = nextSnapshot != lastEmitted
            if (shouldNotify) {
                lastEmitted = nextSnapshot
            }
            return EvaluationDecision(
                shouldNotify = shouldNotify,
                shouldResetConnections = switched && allowResetOnSwitch
            )
        }

        fun reset() {
            lastActivePrimary = null
            lastEmitted = null
        }
    }

    companion object {
        // Deterministic tie-breaking prevents dual-Wi-Fi roaming from flapping primary network selection.
        internal fun <K> selectBestCandidate(
            entries: Map<K, Int>,
            validatedKeys: Set<K>,
            osDefault: K?,
            previousPrimary: K?,
            handleOf: (K) -> Long
        ): K? {
            if (entries.isEmpty()) return null
            val pool = if (entries.keys.any { it in validatedKeys }) {
                entries.entries.filter { it.key in validatedKeys }
            } else {
                entries.entries.toList()
            }
            return pool.maxWithOrNull(
                compareBy<Map.Entry<K, Int>> { it.value }
                    .thenBy { if (it.key == osDefault) 1 else 0 }
                    .thenBy { if (it.key == previousPrimary) 1 else 0 }
                    .thenBy { handleOf(it.key) }
            )?.key
        }

        // Excludes LAN/private/CGNAT/Fake-IP ranges so Wi-Fi gateway DNS IPs never stall after moving to 5G.
        fun isPublicUnicastDnsIp(addr: InetAddress): Boolean {
            if (addr.isAnyLocalAddress ||
                addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isMulticastAddress
            ) {
                return false
            }
            val bytes = addr.address
            return when (addr) {
                is Inet4Address -> {
                    val b0 = bytes[0].toInt() and 0xFF
                    val b1 = bytes[1].toInt() and 0xFF
                    val isCgnat = b0 == 100 && b1 in 64..127
                    val isBenchmarkOrFakeIp = b0 == 198 && b1 in 18..19
                    !isCgnat && !isBenchmarkOrFakeIp
                }
                is Inet6Address -> {
                    val b0 = bytes[0].toInt() and 0xFF
                    val isUniqueLocal = (b0 and 0xFE) == 0xFC
                    !isUniqueLocal
                }
                else -> false
            }
        }

        fun extractPublicIpDns(addresses: Iterable<InetAddress>): List<String> {
            return addresses
                .asSequence()
                .filter { isPublicUnicastDnsIp(it) }
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .distinct()
                .toList()
        }
    }
}
