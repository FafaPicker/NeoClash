package com.neoclash.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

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
    val appendSystemDns: Boolean = false,
    val customDomesticDirect: Boolean = true,
    val prependRules: List<String> = emptyList(),
    val perAppMode: PerAppMode = PerAppMode.OFF,
    val perAppPackages: Set<String> = emptySet(),
    val autoUpdateOnConnect: Boolean = true,
    val bootAutoResume: Boolean = false,
    val ruleProviderMirror: String = "",
    val unifiedDelay: Boolean = true,
    val enforceTlsVerify: Boolean = true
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
            unifiedDelay = settings.unifiedDelay,
            enforceTlsVerify = settings.enforceTlsVerify
        )
    }
}

@Serializable
data class EncryptedBackupPayload(
    val kdf: String = "PBKDF2WithHmacSHA256",
    val iterations: Int = 120_000,
    val saltBase64: String,
    val ivBase64: String,
    val ciphertextBase64: String
)

@Serializable
private data class SecretBackupContent(
    val profiles: List<BackupProfileEntry>,
    val settings: BackupSettingsPayload
)

@Serializable
data class BackupDocument(
    val schemaVersion: Int = 1,
    val exportedAtEpochMs: Long = 0L,
    val redacted: Boolean = true,
    val encrypted: Boolean = false,
    val encryptedPayload: EncryptedBackupPayload? = null,
    val profiles: List<BackupProfileEntry> = emptyList(),
    val settings: BackupSettingsPayload = BackupSettingsPayload()
)

data class BackupImportSummary(
    val redacted: Boolean,
    val importedProfiles: Int,
    val failedProfiles: Int
)

object BackupManager {

    private const val KDF_ALGO = "PBKDF2WithHmacSHA256"
    private const val KDF_ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun exportToJson(
        profiles: List<SubscriptionProfile>,
        settings: UserSettings,
        redactUrls: Boolean,
        redactPackages: Boolean = redactUrls,
        passphrase: String? = null,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
        rawYamlLoader: (String) -> String? = { null }
    ): String {
        val settingsPayload = BackupSettingsPayload.fromUserSettings(settings).let { base ->
            if (redactPackages) base.copy(perAppMode = PerAppMode.OFF, perAppPackages = emptySet()) else base
        }
        if (redactUrls) {
            val doc = BackupDocument(
                schemaVersion = 1,
                exportedAtEpochMs = exportedAtEpochMs,
                redacted = true,
                encrypted = false,
                profiles = emptyList(),
                settings = settingsPayload
            )
            return json.encodeToString(doc)
        }

        val secret = passphrase?.takeIf { it.length >= 6 }
            ?: throw IllegalArgumentException("完整导出必须设置至少 6 位加密口令")
        val exportedProfiles = profiles.mapNotNull { profile ->
            if (profile.url.isNotBlank()) {
                BackupProfileEntry(name = profile.name, url = profile.url)
            } else {
                val yaml = rawYamlLoader(profile.id)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                BackupProfileEntry(name = profile.name, url = "", yamlContent = yaml)
            }
        }
        val plaintext = json.encodeToString(
            SecretBackupContent(
                profiles = exportedProfiles,
                settings = BackupSettingsPayload.fromUserSettings(settings)
            )
        )
        val doc = BackupDocument(
            schemaVersion = 1,
            exportedAtEpochMs = exportedAtEpochMs,
            redacted = false,
            encrypted = true,
            encryptedPayload = encryptString(plaintext, secret),
            profiles = emptyList(),
            settings = BackupSettingsPayload()
        )
        return json.encodeToString(doc)
    }

    fun parseBackupJson(rawJson: String): BackupDocument {
        require(rawJson.isNotBlank()) { "备份文件为空" }
        val doc = json.decodeFromString<BackupDocument>(rawJson)
        require(doc.schemaVersion >= 1) { "不支持的备份版本: ${doc.schemaVersion}" }
        return doc
    }

    fun parseAndCheckEncrypted(rawJson: String): Boolean = parseBackupJson(rawJson).encrypted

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

    internal fun resolveDocumentPayload(
        doc: BackupDocument,
        passphrase: String?
    ): Pair<List<BackupProfileEntry>, BackupSettingsPayload> {
        if (!doc.encrypted) {
            return doc.profiles to doc.settings
        }
        val payload = doc.encryptedPayload ?: throw IllegalArgumentException("加密备份缺少密文数据")
        val secret = passphrase?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("请输入备份解密口令")
        val decrypted = decryptString(payload, secret)
        val content = json.decodeFromString<SecretBackupContent>(decrypted)
        return content.profiles to content.settings
    }

    suspend fun importBackup(
        rawJson: String,
        preferences: AppPreferences,
        profileRepository: ProfileRepository,
        useLocalProxy: Boolean,
        mixedPort: Int,
        proxySecret: String = "",
        passphrase: String? = null
    ): BackupImportSummary {
        val doc = parseBackupJson(rawJson)
        val (resolvedProfiles, resolvedSettings) = resolveDocumentPayload(doc, passphrase)

        preferences.importSettingsSnapshot(resolvedSettings)

        if (doc.redacted || resolvedProfiles.isEmpty()) {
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

        for (entry in resolvedProfiles) {
            val cleanUrl = entry.url.trim()
            if (cleanUrl.isNotEmpty()) {
                if (cleanUrl in existingUrls) continue
                val saved = runCatching {
                    profileRepository.fetchAndSaveProfile(
                        name = entry.name,
                        url = cleanUrl,
                        useLocalProxy = useLocalProxy,
                        mixedPort = mixedPort,
                        proxySecret = proxySecret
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

        val currentActiveId = preferences.currentSettings().activeProfileId
        val activeMissing = currentActiveId == null || profileRepository.getProfile(currentActiveId) == null
        val fallbackId = firstImportedId ?: profileRepository.profiles.value.firstOrNull()?.id
        if (activeMissing && fallbackId != null) {
            preferences.setActiveProfileId(fallbackId)
        }

        return BackupImportSummary(
            redacted = false,
            importedProfiles = imported,
            failedProfiles = failed
        )
    }

    private fun encryptString(plaintext: String, passphrase: String): EncryptedBackupPayload {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val key = deriveAesKey(passphrase, salt, KDF_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        return EncryptedBackupPayload(
            kdf = KDF_ALGO,
            iterations = KDF_ITERATIONS,
            saltBase64 = encoder.encodeToString(salt),
            ivBase64 = encoder.encodeToString(iv),
            ciphertextBase64 = encoder.encodeToString(ciphertext)
        )
    }

    private fun decryptString(payload: EncryptedBackupPayload, passphrase: String): String {
        require(payload.kdf == KDF_ALGO && payload.iterations in 10_000..1_000_000) {
            "不支持的备份加密参数"
        }
        val decoder = Base64.getDecoder()
        val salt = decoder.decode(payload.saltBase64)
        val iv = decoder.decode(payload.ivBase64)
        require(salt.size == SALT_BYTES && iv.size == IV_BYTES) {
            "不支持的备份加密参数"
        }
        val ciphertext = decoder.decode(payload.ciphertextBase64)
        val key = deriveAesKey(passphrase, salt, payload.iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: AEADBadTagException) {
            throw IllegalArgumentException("备份口令错误或备份文件已损坏")
        }
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_LENGTH_BITS)
        try {
            val bytes = SecretKeyFactory.getInstance(KDF_ALGO).generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
