package com.neoclash

import com.neoclash.core.CoreController
import com.neoclash.data.PerAppMode
import com.neoclash.data.ProxyMode
import com.neoclash.data.SubscriptionUserInfo
import com.neoclash.data.TunStack
import com.neoclash.data.UserSettings
import com.neoclash.service.AutomationReceiver
import com.neoclash.service.PhysicalNetworkTracker
import java.net.InetAddress
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2CoreTest {

    @Test
    fun parseSubscriptionUserInfo_handlesStandardCaseInsensitiveAndMalformedHeaders() {
        val parsed = SubscriptionUserInfo.parse(
            "Upload=1048576; download=2097152; TOTAL=10737418240; Expire=1798761600"
        )
        requireNotNull(parsed)
        assertEquals(1048576L, parsed.uploadBytes)
        assertEquals(2097152L, parsed.downloadBytes)
        assertEquals(3145728L, parsed.usedBytes)
        assertEquals(10737418240L, parsed.totalBytes)
        assertEquals(1798761600L, parsed.expireEpochSec)

        val partial = SubscriptionUserInfo.parse("upload=100; expire=not-a-number; negative=-5")
        requireNotNull(partial)
        assertEquals(100L, partial.uploadBytes)
        assertNull(partial.expireEpochSec)
        assertNull(partial.totalBytes)

        assertNull(SubscriptionUserInfo.parse(null))
        assertNull(SubscriptionUserInfo.parse("   "))
        assertNull(SubscriptionUserInfo.parse("garbage-without-equals"))
    }

    @Test
    fun overrideConfigJson_matchesGoPatcherSnakeCaseSchema() {
        val settings = UserSettings(
            proxyMode = ProxyMode.GLOBAL,
            tunStack = TunStack.GVISOR,
            tunMtu = 9000,
            enableIpv6 = true,
            bypassLan = false,
            enableDnsOverride = true,
            appendSystemDns = true,
            customDomesticDirect = true,
            prependRules = listOf("DOMAIN-SUFFIX,corp.local,DIRECT"),
            ruleProviderMirror = "https://mirror.example.invalid/"
        )

        val cfg = settings.toOverrideConfig(
            controllerPort = 19090,
            controllerSecret = "unit-secret",
            systemDnsServers = listOf("192.168.31.1"),
            mixedPort = 17890,
            proxySecret = "unit-proxy-secret"
        )
        val jsonText = Json { encodeDefaults = true }.encodeToString(cfg)
        val obj = Json.parseToJsonElement(jsonText).jsonObject

        assertEquals("19090", obj["controller_port"]?.jsonPrimitive?.content)
        assertEquals("unit-secret", obj["controller_secret"]?.jsonPrimitive?.content)
        assertEquals("unit-proxy-secret", obj["proxy_secret"]?.jsonPrimitive?.content)
        assertEquals("17890", obj["mixed_port"]?.jsonPrimitive?.content)
        assertEquals("global", obj["mode"]?.jsonPrimitive?.content)
        assertEquals("gvisor", obj["tun_stack"]?.jsonPrimitive?.content)
        assertEquals("9000", obj["tun_mtu"]?.jsonPrimitive?.content)
        assertEquals("true", obj["enable_ipv6"]?.jsonPrimitive?.content)
        assertEquals("false", obj["bypass_lan"]?.jsonPrimitive?.content)
        assertEquals("true", obj["enable_dns_override"]?.jsonPrimitive?.content)
        assertEquals("192.168.31.1", obj["system_dns_servers"]?.jsonArray?.get(0)?.jsonPrimitive?.content)
        assertEquals("true", obj["custom_domestic_direct"]?.jsonPrimitive?.content)
        assertEquals("DOMAIN-SUFFIX,corp.local,DIRECT", obj["prepend_rules"]?.jsonArray?.get(0)?.jsonPrimitive?.content)
        assertEquals("1800", obj["min_test_interval_sec"]?.jsonPrimitive?.content)
        assertEquals("https://mirror.example.invalid/", obj["rule_provider_mirror"]?.jsonPrimitive?.content)
        assertEquals("true", obj["unified_delay"]?.jsonPrimitive?.content)
        assertEquals("false", obj["allow_insecure_tls"]?.jsonPrimitive?.content)
        assertTrue(settings.copy(enforceTlsVerify = false).toOverrideConfig(19090, "unit-secret", emptyList()).allowInsecureTls)
        assertFalse(UserSettings().appendSystemDns)
        assertTrue(UserSettings().enforceTlsVerify)
        assertTrue(UserSettings().toOverrideConfig(19090, "unit-secret", listOf("223.5.5.5")).systemDnsServers.isEmpty())
    }

    @Test
    fun sanitizeLogMessage_masksUrlPathsAndTokens() {
        val masked = CoreController.sanitizeLogMessage("fetch failed: https://sub.example.invalid/secret/path?token=xyz")
        assertFalse(masked.contains("secret"))
        assertFalse(masked.contains("xyz"))
        assertTrue(masked.contains("https://sub.example.invalid/•••"))
    }

    @Test
    fun automationTokenAuthorization_enforcesFlagAndConstantTimeMatch() {
        assertFalse(AutomationReceiver.isAuthorized(enabled = false, expectedToken = "abc", providedToken = "abc"))
        assertFalse(AutomationReceiver.isAuthorized(enabled = true, expectedToken = "", providedToken = ""))
        assertFalse(AutomationReceiver.isAuthorized(enabled = true, expectedToken = "abc", providedToken = null))
        assertFalse(AutomationReceiver.isAuthorized(enabled = true, expectedToken = "abc", providedToken = "abd"))
        assertTrue(AutomationReceiver.isAuthorized(enabled = true, expectedToken = "token-123", providedToken = "token-123"))
    }

    @Test
    fun automationBroadcastGate_shortCircuitsOnlyWhenExplicitlyDisabled() {
        assertFalse(AutomationReceiver.shouldShortCircuitSynchronously(null))
        assertFalse(AutomationReceiver.shouldShortCircuitSynchronously(true))
        assertTrue(AutomationReceiver.shouldShortCircuitSynchronously(false))
    }

    @Test
    fun physicalNetworkTracker_selectBestCandidate_breaksDualWifiTiesDeterministically() {
        val handles = mapOf("wifi-a" to 10L, "wifi-b" to 20L, "cell-5g" to 30L)
        val priorities = mapOf("wifi-a" to 2, "wifi-b" to 2, "cell-5g" to 1)

        // Validated cellular beats unvalidated Wi-Fi.
        assertEquals(
            "cell-5g",
            PhysicalNetworkTracker.selectBestCandidate(priorities, setOf("cell-5g"), null, null) { handles[it]!! }
        )
        // OS default breaks dual-Wi-Fi tie.
        assertEquals(
            "wifi-a",
            PhysicalNetworkTracker.selectBestCandidate(priorities, setOf("wifi-a", "wifi-b"), "wifi-a", "wifi-b") { handles[it]!! }
        )
        // Previous primary provides hysteresis when OS default is absent/VPN.
        assertEquals(
            "wifi-a",
            PhysicalNetworkTracker.selectBestCandidate(priorities, setOf("wifi-a", "wifi-b"), "tun0", "wifi-a") { handles[it]!! }
        )
        // Handle provides final deterministic tie-break.
        assertEquals(
            "wifi-b",
            PhysicalNetworkTracker.selectBestCandidate(priorities, setOf("wifi-a", "wifi-b"), "tun0", null) { handles[it]!! }
        )
    }

    @Test
    fun kernelTunParamsDiff_distinguishesHotReloadFromEstablishRebuild() {
        val base = UserSettings(
            proxyMode = ProxyMode.RULE,
            tunStack = TunStack.MIXED,
            tunMtu = 1500,
            enableIpv6 = false,
            bypassLan = true,
            perAppMode = PerAppMode.BLACKLIST,
            perAppPackages = setOf("com.example.bank")
        )
        val ruleAndModeOnlyChange = base.copy(
            proxyMode = ProxyMode.DIRECT,
            tunStack = TunStack.SYSTEM,
            prependRules = listOf("DOMAIN,a.com,DIRECT")
        )
        assertEquals(base.toKernelTunParams(), ruleAndModeOnlyChange.toKernelTunParams())

        val mtuChange = base.copy(tunMtu = 9000)
        assertNotEquals(base.toKernelTunParams(), mtuChange.toKernelTunParams())

        val perAppChange = base.copy(perAppPackages = setOf("com.example.bank", "com.example.pay"))
        assertNotEquals(base.toKernelTunParams(), perAppChange.toKernelTunParams())
    }

    @Test
    fun physicalNetworkTracker_filtersNonPublicDnsAndResetsAcrossNullGap() {
        val addrs = listOf(
            InetAddress.getByName("192.168.31.1"),
            InetAddress.getByName("10.0.0.1"),
            InetAddress.getByName("100.64.0.1"),
            InetAddress.getByName("198.18.0.2"),
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("fd00::1"),
            InetAddress.getByName("223.5.5.5"),
            InetAddress.getByName("211.136.192.6"),
            InetAddress.getByName("223.5.5.5")
        )
        assertEquals(
            listOf("223.5.5.5", "211.136.192.6"),
            PhysicalNetworkTracker.extractPublicIpDns(addrs)
        )

        val evaluator = PhysicalNetworkTracker.PrimaryNetworkChangeEvaluator<String>()
        val first = evaluator.evaluate("wifi", listOf("223.5.5.5"), privateDnsActive = false, allowResetOnSwitch = false)
        assertTrue(first.shouldNotify)
        assertFalse(first.shouldResetConnections)

        // Duplicate RSSI/bandwidth callback with identical state must not emit redundant Binder IPC.
        val dup = evaluator.evaluate("wifi", listOf("223.5.5.5"), privateDnsActive = false, allowResetOnSwitch = true)
        assertFalse(dup.shouldNotify)
        assertFalse(dup.shouldResetConnections)

        // Wi-Fi drops leaving a transient null gap before 5G comes up.
        val gap = evaluator.evaluate(null, emptyList(), privateDnsActive = false, allowResetOnSwitch = true)
        assertTrue(gap.shouldNotify)
        assertFalse(gap.shouldResetConnections)

        // 5G arriving after null gap must still trigger connection reset relative to last active Wi-Fi.
        val cellular = evaluator.evaluate("cell-5g", listOf("211.136.192.6"), privateDnsActive = false, allowResetOnSwitch = true)
        assertTrue(cellular.shouldNotify)
        assertTrue(cellular.shouldResetConnections)
    }
}
