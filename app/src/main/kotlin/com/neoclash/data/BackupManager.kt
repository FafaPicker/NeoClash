package com.neoclash.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException

@Serializable
data class BackupProfileEntry(
    val name: String,
    val url: String = "",
    val yamlContent: String = ""
)

@Serializable
data class BackupSettingsPayload(
    val proxyMode: ProxyMode = ProxyMode.RULE,
    val tunStack: TunStack = TunStack.GVISOR,
    val tunMtu: Int = 1500,
    val enableIpv6: Boolean = false,
    val bypassLan: Boolean = true,
    val enableDnsOverride: Boolean = true,
    val appendSystemDns: Boolean = true,
    val customDomesticDirect: Boolean = true,
    val prependRules: List<String> = emptyList(),
    val perAppMode: PerAppMode = PerAppMode.OFF,
    val perAppPackages: Set<String> = emptySet(),
    val autoUpdateOnConnect: Boolean = true,
    val bootAutoResume: Boolean = false,
    val ruleProviderMirror: String = "",
    val unifiedDelay: Boolean = true
) {
    companion object {
        fun fromUserSettings(settings: UserSettings): BackupSettingsPayload = BackupSettingsPayload(
            proxyMode = settings.proxyMode,
            tunStack = settings.tunStack,
            tunMtu = settings.tunMtu,
            enableIpv6 = settings.enableIpv6,
            bypassLan = settings.bypassLan,
            enableDnsOverride = settings.enableDnsOverride,
            appendSystemDns = settings.appendSystemDns,
            customDomesticDirect = settings.customDomesticDirect,
            prependRules = settings.prependRules,
            perAppMode = settings.perAppMode,
            perAppPackages = settings.perAppPackages,
            autoUpdateOnConnect = settings.autoUpdateOnConnect,
            bootAutoResume = settings.bootAutoResume,
            ruleProviderMirror = settings.ruleProviderMirror,
            unifiedDelay = settings.unifiedDelay
        )
    }
}

@Serializable
data class BackupDocument(
    val schemaVersion: Int = 1,
    val exportedAtEpochMs: Long = 0L,
    val redacted: Boolean = true,
    val profiles: List<BackupProfileEntry> = emptyList(),
    val settings: BackupSettingsPayload = BackupSettingsPayload()
)

data class BackupImportSummary(
    val redacted: Boolean,
    val importedProfiles: Int,
    val failedProfiles: Int
)

object BackupManager {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun exportToJson(
        profiles: List<SubscriptionProfile>,
        settings: UserSettings,
        redactUrls: Boolean,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
        rawYamlLoader: (String) -> String? = { null }
    ): String {
        val exportedProfiles = if (redactUrls) {
            emptyList()
        } else {
            profiles.mapNotNull { profile ->
                if (profile.url.isNotBlank()) {
                    BackupProfileEntry(name = profile.name, url = profile.url)
                } else {
                    val yaml = rawYamlLoader(profile.id)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    BackupProfileEntry(name = profile.name, url = "", yamlContent = yaml)
                }
            }
        }
        val doc = BackupDocument(
            schemaVersion = 1,
            exportedAtEpochMs = exportedAtEpochMs,
            redacted = redactUrls,
            profiles = exportedProfiles,
            settings = BackupSettingsPayload.fromUserSettings(settings)
        )
        return json.encodeToString(doc)
    }

    fun parseBackupJson(rawJson: String): BackupDocument {
        require(rawJson.isNotBlank()) { "备份文件为空" }
        val doc = json.decodeFromString<BackupDocument>(rawJson)
        require(doc.schemaVersion >= 1) { "不支持的备份版本: ${doc.schemaVersion}" }
        return doc
    }

    suspend fun writeToUri(context: Context, uri: Uri, content: String) = withContext(Dispatchers.IO) {
        val out = context.contentResolver.openOutputStream(uri)
            ?: throw IOException("无法写入目标文件")
        out.bufferedWriter().use { it.write(content) }
    }

    suspend fun readFromUri(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("无法读取所选文件")
        input.bufferedReader().use { it.readText() }
    }

    suspend fun importBackup(
        rawJson: String,
        preferences: AppPreferences,
        profileRepository: ProfileRepository,
        useLocalProxy: Boolean,
        mixedPort: Int
    ): BackupImportSummary {
        val doc = parseBackupJson(rawJson)
        preferences.importSettingsSnapshot(doc.settings)

        if (doc.redacted || doc.profiles.isEmpty()) {
            return BackupImportSummary(
                redacted = doc.redacted,
                importedProfiles = 0,
                failedProfiles = 0
            )
        }

        val existingUrls = profileRepository.profiles.value.mapNotNull { it.url.takeIf(String::isNotBlank) }.toSet()
        val existingLocalNames = profileRepository.profiles.value
            .filter { it.url.isBlank() }
            .map { it.name }
            .toSet()
        var imported = 0
        var failed = 0
        var firstImportedId: String? = null

        for (entry in doc.profiles) {
            val cleanUrl = entry.url.trim()
            if (cleanUrl.isNotEmpty()) {
                if (cleanUrl in existingUrls) continue
                val saved = runCatching {
                    profileRepository.fetchAndSaveProfile(
                        name = entry.name,
                        url = cleanUrl,
                        useLocalProxy = useLocalProxy,
                        mixedPort = mixedPort
                    )
                }.getOrNull()
                if (saved != null) {
                    imported++
                    if (firstImportedId == null) firstImportedId = saved.id
                } else {
                    failed++
                }
            } else if (entry.yamlContent.isNotBlank()) {
                if (entry.name in existingLocalNames) continue
                val saved = runCatching {
                    profileRepository.importRawYaml(entry.name, entry.yamlContent)
                }.getOrNull()
                if (saved != null) {
                    imported++
                    if (firstImportedId == null) firstImportedId = saved.id
                } else {
                    failed++
                }
            }
        }

        if (preferences.currentSettings().activeProfileId == null && firstImportedId != null) {
            preferences.setActiveProfileId(firstImportedId)
        }

        return BackupImportSummary(
            redacted = false,
            importedProfiles = imported,
            failedProfiles = failed
        )
    }
}
