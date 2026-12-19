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
import java.util.concurrent.ConcurrentHashMap

class PhysicalNetworkTracker(
    context: Context,
    private val onPrimaryNetworkChanged: (Network?, List<String>, Boolean) -> Unit
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val trackedNetworks = ConcurrentHashMap<Network, NetworkState>()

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
        currentPrimary = null
        registered = false
    }

    private fun reevaluatePrimary(resetOnSwitch: Boolean) {
        val candidate = selectBestNetwork()
        val state = candidate?.let { trackedNetworks[it] }
        val dnsList = extractPureIpDns(state?.linkProperties)
        val privateDnsActive = state?.linkProperties?.isPrivateDnsActive == true

        val switched = candidate != null && currentPrimary != null && candidate != currentPrimary
        currentPrimary = candidate
        onPrimaryNetworkChanged(candidate, dnsList, privateDnsActive)

        if (switched && resetOnSwitch) {
            // Drop stale sockets bound to the previous interface IP (e.g. Wi-Fi -> 5G) so QUIC/TCP
            // recovers immediately instead of hanging until timeout.
            Neoclashcore.resetConnections()
        }
    }

    private fun selectBestNetwork(): Network? {
        return trackedNetworks.entries
            .filter { (_, st) -> st.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
            .maxByOrNull { (_, st) -> transportPriority(st.capabilities) }
            ?.key
            ?: trackedNetworks.entries
                .maxByOrNull { (_, st) -> transportPriority(st.capabilities) }
                ?.key
    }

    private fun transportPriority(caps: NetworkCapabilities): Int = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
        else -> 0
    }

    private fun extractPureIpDns(lp: LinkProperties?): List<String> {
        if (lp == null) return emptyList()
        return lp.dnsServers
            .asSequence()
            .filter { it is Inet4Address || it is Inet6Address }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .distinct()
            .toList()
    }
}
