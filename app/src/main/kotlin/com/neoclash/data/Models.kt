package com.neoclash.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ProxyMode(val wireValue: String, val label: String) {
    RULE("rule", "Rule"),
    GLOBAL("global", "Global"),
    DIRECT("direct", "Direct")
}

@Serializable
enum class TunStack(val wireValue: String, val label: String) {
    MIXED("mixed", "Mixed"),
    SYSTEM("system", "System"),
    GVISOR("gvisor", "gVisor")
}

@Serializable
enum class PerAppMode {
    OFF,
    BLACKLIST,
    WHITELIST
}

@Serializable
data class SubscriptionUserInfo(
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireEpochSec: Long? = null
) {
    val usedBytes: Long?
        get() = if (uploadBytes != null || downloadBytes != null) {
            (uploadBytes ?: 0L) + (downloadBytes ?: 0L)
        } else {
            null
        }

    companion object {
        // Parses standard "upload=...; download=...; total=...; expire=..." headers fault-tolerantly
        // so non-standard airport responses never fail a subscription refresh.
        fun parse(headerValue: String?): SubscriptionUserInfo? {
            val raw = headerValue?.trim().orEmpty()
            if (raw.isEmpty()) return null

            var upload: Long? = null
            var download: Long? = null
            var total: Long? = null
            var expire: Long? = null

            for (part in raw.split(';')) {
                val kv = part.split('=', limit = 2)
                if (kv.size != 2) continue
                val key = kv[0].trim().lowercase()
                val value = kv[1].trim().toLongOrNull() ?: continue
                if (value < 0) continue
                when (key) {
                    "upload" -> upload = value
                    "download" -> download = value
                    "total" -> total = value
                    "expire" -> expire = value
                }
            }

            if (upload == null && download == null && total == null && expire == null) {
                return null
            }
            return SubscriptionUserInfo(
                uploadBytes = upload,
                downloadBytes = download,
                totalBytes = total,
                expireEpochSec = expire
            )
        }
    }
}

@Serializable
data class SubscriptionProfile(
    val id: String,
    val name: String,
    val url: String,
    val updatedAtEpochMs: Long,
    val userInfo: SubscriptionUserInfo? = null,
    val insecureNodeCount: Int = -1
)

// Mirrors core/neoclashcore/patcher.go OverrideOptions JSON contract.
@Serializable
data class OverrideConfig(
    @SerialName("controller_port") val controllerPort: Int = 0,
    @SerialName("controller_secret") val controllerSecret: String = "",
    @SerialName("proxy_secret") val proxySecret: String = "",
    @SerialName("mixed_port") val mixedPort: Int = 7890,
    @SerialName("mode") val mode: String = ProxyMode.RULE.wireValue,
    @SerialName("tun_stack") val tunStack: String = TunStack.GVISOR.wireValue,
    @SerialName("tun_mtu") val tunMtu: Int = 1500,
    @SerialName("enable_ipv6") val enableIpv6: Boolean = false,
    @SerialName("bypass_lan") val bypassLan: Boolean = true,
    @SerialName("enable_dns_override") val enableDnsOverride: Boolean = true,
    @SerialName("system_dns_servers") val systemDnsServers: List<String> = emptyList(),
    @SerialName("custom_domestic_direct") val customDomesticDirect: Boolean = true,
    @SerialName("prepend_rules") val prependRules: List<String> = emptyList(),
    @SerialName("min_test_interval_sec") val minTestIntervalSec: Int = 1800,
    @SerialName("rule_provider_mirror") val ruleProviderMirror: String = "",
    @SerialName("unified_delay") val unifiedDelay: Boolean = true,
    @SerialName("allow_insecure_tls") val allowInsecureTls: Boolean = false
)

// Fields baked into Android VpnService.Builder.establish(); only changes here require rebuilding masterPfd.
data class KernelTunParams(
    val mtu: Int,
    val enableIpv6: Boolean,
    val bypassLan: Boolean,
    val perAppMode: PerAppMode,
    val perAppPackages: Set<String>
)

data class UserSettings(
    val activeProfileId: String? = null,
    val proxyMode: ProxyMode = ProxyMode.RULE,
    val tunStack: TunStack = TunStack.GVISOR,
    val tunMtu: Int = 1500,
    val enableIpv6: Boolean = false,
    val bypassLan: Boolean = true,
    val enableDnsOverride: Boolean = true,
    val appendSystemDns: Boolean = false,
    val customDomesticDirect: Boolean = true,
    val prependRules: List<String> = emptyList(),
    val perAppMode: PerAppMode = PerAppMode.OFF,
    val perAppPackages: Set<String> = emptySet(),
    val autoUpdateOnConnect: Boolean = true,
    val externalBroadcastEnabled: Boolean = false,
    val externalBroadcastToken: String = "",
    val bootAutoResume: Boolean = false,
    val ruleProviderMirror: String = "",
    val unifiedDelay: Boolean = true,
    val enforceTlsVerify: Boolean = true
) {
    fun toKernelTunParams(): KernelTunParams = KernelTunParams(
        mtu = tunMtu,
        enableIpv6 = enableIpv6,
        bypassLan = bypassLan,
        perAppMode = perAppMode,
        perAppPackages = perAppPackages
    )

    fun toOverrideConfig(
        controllerPort: Int,
        controllerSecret: String,
        systemDnsServers: List<String>,
        mixedPort: Int = 0,
        proxySecret: String = ""
    ): OverrideConfig = OverrideConfig(
        controllerPort = controllerPort,
        controllerSecret = controllerSecret,
        proxySecret = proxySecret,
        mixedPort = mixedPort,
        mode = proxyMode.wireValue,
        tunStack = tunStack.wireValue,
        tunMtu = tunMtu,
        enableIpv6 = enableIpv6,
        bypassLan = bypassLan,
        enableDnsOverride = enableDnsOverride,
        systemDnsServers = if (appendSystemDns) systemDnsServers else emptyList(),
        customDomesticDirect = customDomesticDirect,
        prependRules = prependRules,
        minTestIntervalSec = 1800,
        ruleProviderMirror = ruleProviderMirror,
        unifiedDelay = unifiedDelay,
        allowInsecureTls = !enforceTlsVerify
    )
}
