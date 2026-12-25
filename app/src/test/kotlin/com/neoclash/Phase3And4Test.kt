package com.neoclash

import com.neoclash.core.LogRingBuffer
import com.neoclash.core.MihomoApiClient
import com.neoclash.data.BackupManager
import com.neoclash.data.PerAppMode
import com.neoclash.data.ProfileRepository
import com.neoclash.data.ProfileYamlPreviewParser
import com.neoclash.data.ProxyMode
import com.neoclash.data.ProxySnapshotStore
import com.neoclash.data.SubscriptionProfile
import com.neoclash.data.TunStack
import com.neoclash.data.UserSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3And4Test {

    @Test
    fun backupExportAndParse_supportsFullAndRedactedModes() {
        val profiles = listOf(
            SubscriptionProfile(
                id = "p1",
                name = "TestSub",
                url = "https://sub.example.invalid/token123",
                updatedAtEpochMs = 1000L
            ),
            SubscriptionProfile(
                id = "p2",
                name = "LocalYaml",
                url = "",
                updatedAtEpochMs = 2000L
            )
        )
        val settings = UserSettings(
            proxyMode = ProxyMode.GLOBAL,
            tunStack = TunStack.GVISOR,
            tunMtu = 9000,
            enableIpv6 = true,
            bypassLan = true,
            enableDnsOverride = true,
            appendSystemDns = false,
            customDomesticDirect = true,
            prependRules = listOf("DOMAIN-SUFFIX,corp.local,DIRECT"),
            perAppMode = PerAppMode.BLACKLIST,
            perAppPackages = setOf("com.example.bank"),
            autoUpdateOnConnect = false,
            bootAutoResume = true,
            ruleProviderMirror = "https://mirror.example.invalid/"
        )

        val fullJson = BackupManager.exportToJson(
            profiles = profiles,
            settings = settings,
            redactUrls = false,
            passphrase = "strong-test-passphrase",
            exportedAtEpochMs = 12345L,
            rawYamlLoader = { id -> if (id == "p2") "proxies:\n  - name: LocalNode\n    type: socks5\n" else null }
        )
        assertFalse(fullJson.contains("sub.example.invalid"))
        assertFalse(fullJson.contains("LocalNode"))
        assertTrue(BackupManager.parseAndCheckEncrypted(fullJson))
        val fullDoc = BackupManager.parseBackupJson(fullJson)
        assertFalse(fullDoc.redacted)
        assertTrue(fullDoc.encrypted)
        assertTrue(fullDoc.profiles.isEmpty())
        assertTrue(runCatching { BackupManager.resolveDocumentPayload(fullDoc, "wrong-pass") }.isFailure)
        val (decryptedProfiles, decryptedSettings) = BackupManager.resolveDocumentPayload(fullDoc, "strong-test-passphrase")
        assertEquals(2, decryptedProfiles.size)
        assertEquals("https://sub.example.invalid/token123", decryptedProfiles[0].url)
        assertEquals("LocalYaml", decryptedProfiles[1].name)
        assertTrue(decryptedProfiles[1].yamlContent.contains("LocalNode"))
        assertEquals(TunStack.GVISOR, decryptedSettings.tunStack)
        assertEquals(setOf("com.example.bank"), decryptedSettings.perAppPackages)

        assertTrue(runCatching {
            BackupManager.exportToJson(profiles, settings, redactUrls = false, passphrase = "123")
        }.isFailure)

        val redactedJson = BackupManager.exportToJson(
            profiles = profiles,
            settings = settings,
            redactUrls = true,
            redactPackages = true,
            exportedAtEpochMs = 12345L,
            rawYamlLoader = { "proxies:\n  - name: SecretLocalNode\n" }
        )
        assertFalse(redactedJson.contains("sub.example.invalid"))
        assertFalse(redactedJson.contains("SecretLocalNode"))
        assertFalse(redactedJson.contains("com.example.bank"))
        val redactedDoc = BackupManager.parseBackupJson(redactedJson)
        assertTrue(redactedDoc.redacted)
        assertFalse(redactedDoc.encrypted)
        assertTrue(redactedDoc.profiles.isEmpty())
        assertEquals(listOf("DOMAIN-SUFFIX,corp.local,DIRECT"), redactedDoc.settings.prependRules)
        assertEquals(PerAppMode.OFF, redactedDoc.settings.perAppMode)
        assertTrue(redactedDoc.settings.perAppPackages.isEmpty())
    }

    @Test
    fun profileRepository_enforcesHttpsAndMasksTokens() {
        ProfileRepository.requireHttpsUrl("https://sub.example.invalid/s/abc")
        assertTrue(runCatching { ProfileRepository.requireHttpsUrl("http://sub.example.invalid/s/abc") }.isFailure)
        assertEquals("https://sub.example.invalid/•••", ProfileRepository.maskSubscriptionUrl("https://sub.example.invalid/s/secret?k=1"))
        assertEquals("本地 YAML 导入", ProfileRepository.maskSubscriptionUrl(""))
    }

    @Test
    fun backupParse_ignoresUnknownFieldsAndRejectsInvalidVersion() {
        val raw = """
            {
              "schemaVersion": 1,
              "exportedAtEpochMs": 99,
              "redacted": true,
              "futureField": "ignored",
              "profiles": [],
              "settings": { "tunMtu": 1500, "unknownSetting": true }
            }
        """.trimIndent()
        val parsed = BackupManager.parseBackupJson(raw)
        assertEquals(1, parsed.schemaVersion)
        assertEquals(1500, parsed.settings.tunMtu)

        val badResult = runCatching {
            BackupManager.parseBackupJson("""{"schemaVersion":0}""")
        }
        assertTrue(badResult.isFailure)
    }

    @Test
    fun parseProxiesSnapshot_ordersGroupsFiltersHiddenAndExtractsDelays() {
        val raw = """
            {
              "proxies": {
                "GLOBAL": {
                  "type": "Selector",
                  "now": "Proxy",
                  "all": ["Proxy", "Auto", "DIRECT"],
                  "hidden": false
                },
                "Auto": {
                  "type": "URLTest",
                  "now": "HK-01",
                  "all": ["HK-01", "JP-01"],
                  "hidden": false
                },
                "Proxy": {
                  "type": "Selector",
                  "now": "Auto",
                  "all": ["Auto", "HK-01", "JP-01"],
                  "hidden": false
                },
                "InternalHidden": {
                  "type": "Selector",
                  "now": "DIRECT",
                  "all": ["DIRECT"],
                  "hidden": true
                },
                "HK-01": {
                  "type": "VLESS",
                  "history": [{"time": "t1", "delay": 210}, {"time": "t2", "delay": 95}]
                },
                "JP-01": {
                  "type": "Hysteria2",
                  "history": []
                }
              }
            }
        """.trimIndent()

        val ruleSnap = MihomoApiClient.parseProxiesSnapshot(raw, includeGlobal = false)
        assertEquals(listOf("Proxy", "Auto"), ruleSnap.groups.map { it.name })
        assertTrue(ruleSnap.groups[0].isSelectable)
        assertFalse(ruleSnap.groups[1].isSelectable)
        assertEquals(95, ruleSnap.nodesByName["HK-01"]?.delayMs)
        assertEquals(0, ruleSnap.nodesByName["JP-01"]?.delayMs)
        assertEquals("Hysteria2", ruleSnap.nodesByName["JP-01"]?.type)

        val globalSnap = MihomoApiClient.parseProxiesSnapshot(raw, includeGlobal = true)
        assertEquals("GLOBAL", globalSnap.groups.first().name)
    }

    @Test
    fun parseTrafficAndConnections_handlesNullConnectionsAndFormatsChain() {
        val traffic = MihomoApiClient.parseTrafficSample(
            """{"up":1024,"down":20480,"upTotal":50000,"downTotal":900000}"""
        )
        assertNotNull(traffic)
        assertEquals(1024L, traffic!!.upBps)
        assertEquals(20480L, traffic.downBps)
        assertEquals(900000L, traffic.downTotalBytes)

        val emptySnap = MihomoApiClient.parseConnectionsSnapshot(
            """{"uploadTotal":10,"downloadTotal":20,"connections":null}"""
        )
        assertNotNull(emptySnap)
        assertTrue(emptySnap!!.connections.isEmpty())

        val activeSnap = MihomoApiClient.parseConnectionsSnapshot(
            """
            {
              "uploadTotal": 100,
              "downloadTotal": 200,
              "connections": [
                {
                  "id": "conn-1",
                  "metadata": {
                    "network": "tcp",
                    "type": "TUN",
                    "destinationIP": "1.1.1.1",
                    "destinationPort": "443",
                    "host": "example.com"
                  },
                  "upload": 55,
                  "download": 120,
                  "start": "2026-12-18T14:00:00Z",
                  "chains": ["HK-01", "Proxy"],
                  "rule": "DOMAIN-SUFFIX",
                  "rulePayload": "example.com"
                }
              ]
            }
            """.trimIndent()
        )
        assertNotNull(activeSnap)
        val item = activeSnap!!.connections.single()
        assertEquals("example.com", item.host)
        assertEquals("TCP", item.network)
        assertEquals("Proxy → HK-01", item.chainText)
        assertEquals("DOMAIN-SUFFIX", item.rule)
    }

    @Test
    fun logRingBuffer_capsAt500EntriesEvictingOldest() {
        val ring = LogRingBuffer(maxSize = 500)
        for (i in 1..650) {
            ring.append("info", "msg-$i")
        }
        val items = ring.snapshot()
        assertEquals(500, items.size)
        assertEquals("msg-151", items.first().payload)
        assertEquals("msg-650", items.last().payload)

        ring.clear()
        assertTrue(ring.snapshot().isEmpty())

        ring.appendBatch((1..520).map { "info" to "batch-$it" })
        val batched = ring.snapshot()
        assertEquals(500, batched.size)
        assertEquals("batch-21", batched.first().payload)
        assertEquals("batch-520", batched.last().payload)
    }

    @Test
    fun validateClashYaml_rejectsHtmlAndNonClashAndAcceptsValidConfig() {
        val valid = """
            proxies:
              - name: TestNode
                type: socks5
                server: 127.0.0.1
                port: 1080
        """.trimIndent()
        ProfileRepository.validateClashYaml(valid)
        ProfileRepository.validateClashYaml("""{"proxies":[{"name":"J1","type":"socks5"}]}""")

        assertTrue(runCatching { ProfileRepository.validateClashYaml("   ") }.isFailure)
        assertTrue(runCatching { ProfileRepository.validateClashYaml("<!DOCTYPE html><html>error</html>") }.isFailure)
        assertTrue(runCatching { ProfileRepository.validateClashYaml("<html>502 Bad Gateway</html>") }.isFailure)
        assertTrue(runCatching { ProfileRepository.validateClashYaml("message: expired subscription") }.isFailure)
        assertTrue(runCatching { ProfileRepository.validateClashYaml("error:\n  rules: invalid") }.isFailure)
    }

    @Test
    fun profileYamlPreviewParser_supportsQuotedKeysAndIncludeAllFilters() {
        val yaml = """
            proxies:
              - "name": "HK 01"
                "type": vless
              - "name": "HK BAD"
                "type": vless
              - "name": "JP 01"
                "type": trojan
            proxy-groups:
              - "name": "HK Auto"
                "type": url-test
                include-all: true
                filter: "HK"
                exclude-filter: "BAD"
              - "name": "All Select"
                "type": select
                include-all-proxies: true
                proxies:
                  - "HK Auto"
        """.trimIndent()
        val snap = ProfileYamlPreviewParser.parse(yaml)
        assertEquals(listOf("HK Auto", "All Select"), snap.groups.map { it.name })
        assertEquals(listOf("HK 01"), snap.groups[0].all)
        assertEquals(listOf("HK Auto", "HK 01", "HK BAD", "JP 01"), snap.groups[1].all)
        assertEquals("VLESS", snap.nodesByName["HK 01"]?.type)
        assertEquals("Trojan", snap.nodesByName["JP 01"]?.type)
    }

    @Test
    fun profileYamlPreviewParser_handlesBlockAndFlowSyntaxAndPendingOverlay() {
        val yaml = """
            proxies:
              - { name: "🇭🇰 HK 01", type: vless, server: 1.1.1.1, port: 443 }
              - name: '🇯🇵 JP 01'
                type: hy2
                server: 2.2.2.2
            proxy-groups:
            - name: "🚀 Proxy"
              type: select
              proxies:
              - "🇭🇰 HK 01"
              - "🇯🇵 JP 01"
              - DIRECT
            - { name: Auto, type: url-test, proxies: ["🇭🇰 HK 01", "🇯🇵 JP 01"] }
            - name: HiddenHelper
              type: select
              hidden: true
              proxies:
              - DIRECT
        """.trimIndent()

        val snap = ProfileYamlPreviewParser.parse(yaml)
        assertEquals(listOf("🚀 Proxy", "Auto"), snap.groups.map { it.name })
        assertTrue(snap.groups[0].isSelectable)
        assertFalse(snap.groups[1].isSelectable)
        assertEquals("🇭🇰 HK 01", snap.groups[0].now)
        assertEquals("VLESS", snap.nodesByName["🇭🇰 HK 01"]?.type)
        assertEquals("Hysteria2", snap.nodesByName["🇯🇵 JP 01"]?.type)

        val overlaid = ProxySnapshotStore.applyPendingSelections(
            snap,
            mapOf("🚀 Proxy" to "🇯🇵 JP 01", "Auto" to "🇯🇵 JP 01")
        )
        assertEquals("🇯🇵 JP 01", overlaid.groups[0].now)
        // Non-selectable URLTest group should ignore manual pending selection override.
        assertEquals("🇭🇰 HK 01", overlaid.groups[1].now)
    }

    @Test
    fun profileYamlPreviewParser_unescapesYamlUnicodeAndQuotedStrings() {
        val yaml = """
            proxies:
              - { name: "\U0001F1ED\U0001F1F0 \U00002708 HK \"01\" #fast", type: vless, server: 1.1.1.1, port: 443 }
              - name: "\uD83D\uDE80 \x4A\x50 Node"
                type: trojan
                server: 2.2.2.2
              - name: 'US ''West'' #raw'
                type: hy2
                server: 3.3.3.3
            proxy-groups:
              - name: "\U0001F680 Proxy"
                type: select
                proxies:
                  - "\U0001F1ED\U0001F1F0 \U00002708 HK \"01\" #fast"
                  - "\uD83D\uDE80 \x4A\x50 Node"
                  - 'US ''West'' #raw'
        """.trimIndent()

        val snap = ProfileYamlPreviewParser.parse(yaml)
        assertEquals(listOf("🚀 Proxy"), snap.groups.map { it.name })
        val expectedMembers = listOf("🇭🇰 ✈ HK \"01\" #fast", "🚀 JP Node", "US 'West' #raw")
        assertEquals(expectedMembers, snap.groups[0].all)
        assertEquals("VLESS", snap.nodesByName[expectedMembers[0]]?.type)
        assertEquals("Trojan", snap.nodesByName[expectedMembers[1]]?.type)
        assertEquals("Hysteria2", snap.nodesByName[expectedMembers[2]]?.type)
    }

    @Test
    fun profileRepository_countsInsecureTlsNodesAcrossYamlStyles() {
        val yaml = """
            proxies:
              - name: BlockInsecure
                skip-cert-verify: true
              - name: BlockSecure
                skip-cert-verify: false
              # skip-cert-verify: true
              - { name: FlowQuoted, "skip-cert-verify": 'True' }
              - { name: FlowInlineComment, skip-cert-verify: true # temporary }
              - { name: FlowA, skip-cert-verify: true }, { name: FlowB, skip-cert-verify: "true" }
        """.trimIndent()
        assertEquals(5, ProfileRepository.countInsecureTlsNodes(yaml))
        assertEquals(0, ProfileRepository.countInsecureTlsNodes("proxies:\n  - name: Safe\n    skip-cert-verify: false\n"))
    }
}
