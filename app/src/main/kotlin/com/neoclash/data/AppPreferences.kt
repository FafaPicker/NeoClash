package com.neoclash.data

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.neoclash.service.AutomationReceiver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.SecureRandom

private val Context.appDataStore: DataStore<Preferences> by preferencesDataStore(name = "neoclash_prefs")

class AppPreferences(private val context: Context) {

    private object Keys {
        val ACTIVE_PROFILE_ID = stringPreferencesKey("active_profile_id")
        val PROXY_MODE = stringPreferencesKey("proxy_mode")
        val TUN_STACK = stringPreferencesKey("tun_stack")
        val TUN_MTU = intPreferencesKey("tun_mtu")
        val ENABLE_IPV6 = booleanPreferencesKey("enable_ipv6")
        val BYPASS_LAN = booleanPreferencesKey("bypass_lan")
        val ENABLE_DNS_OVERRIDE = booleanPreferencesKey("enable_dns_override")
        val APPEND_SYSTEM_DNS = booleanPreferencesKey("append_system_dns")
        val CUSTOM_DOMESTIC_DIRECT = booleanPreferencesKey("custom_domestic_direct")
        val PREPEND_RULES = stringPreferencesKey("prepend_rules")
        val PER_APP_MODE = stringPreferencesKey("per_app_mode")
        val PER_APP_PACKAGES = stringSetPreferencesKey("per_app_packages")
        val AUTO_UPDATE_ON_CONNECT = booleanPreferencesKey("auto_update_on_connect")
        val EXTERNAL_BROADCAST_ENABLED = booleanPreferencesKey("external_broadcast_enabled")
        val EXTERNAL_BROADCAST_TOKEN = stringPreferencesKey("external_broadcast_token")
        val BOOT_AUTO_RESUME = booleanPreferencesKey("boot_auto_resume")
        val RULE_PROVIDER_MIRROR = stringPreferencesKey("rule_provider_mirror")
        val UNIFIED_DELAY = booleanPreferencesKey("unified_delay")
        val ENFORCE_TLS_VERIFY = booleanPreferencesKey("enforce_tls_verify")
    }

    val settingsFlow: Flow<UserSettings> = context.appDataStore.data.map { prefs ->
        UserSettings(
            activeProfileId = prefs[Keys.ACTIVE_PROFILE_ID],
            proxyMode = parseEnum(prefs[Keys.PROXY_MODE], ProxyMode.RULE),
            tunStack = parseEnum(prefs[Keys.TUN_STACK], TunStack.GVISOR),
            tunMtu = prefs[Keys.TUN_MTU] ?: 1500,
            enableIpv6 = prefs[Keys.ENABLE_IPV6] ?: false,
            bypassLan = prefs[Keys.BYPASS_LAN] ?: true,
            enableDnsOverride = prefs[Keys.ENABLE_DNS_OVERRIDE] ?: true,
            appendSystemDns = prefs[Keys.APPEND_SYSTEM_DNS] ?: false,
            customDomesticDirect = prefs[Keys.CUSTOM_DOMESTIC_DIRECT] ?: true,
            prependRules = prefs[Keys.PREPEND_RULES]
                ?.lineSequence()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toList()
                ?: emptyList(),
            perAppMode = parseEnum(prefs[Keys.PER_APP_MODE], PerAppMode.OFF),
            perAppPackages = prefs[Keys.PER_APP_PACKAGES] ?: emptySet(),
            autoUpdateOnConnect = prefs[Keys.AUTO_UPDATE_ON_CONNECT] ?: true,
            externalBroadcastEnabled = prefs[Keys.EXTERNAL_BROADCAST_ENABLED] ?: false,
            externalBroadcastToken = prefs[Keys.EXTERNAL_BROADCAST_TOKEN].orEmpty(),
            bootAutoResume = prefs[Keys.BOOT_AUTO_RESUME] ?: false,
            ruleProviderMirror = prefs[Keys.RULE_PROVIDER_MIRROR].orEmpty(),
            unifiedDelay = prefs[Keys.UNIFIED_DELAY] ?: true,
            enforceTlsVerify = prefs[Keys.ENFORCE_TLS_VERIFY] ?: true
        )
    }

    suspend fun currentSettings(): UserSettings = settingsFlow.first()

    suspend fun setActiveProfileId(id: String?) {
        context.appDataStore.edit { prefs ->
            if (id.isNullOrBlank()) prefs.remove(Keys.ACTIVE_PROFILE_ID)
            else prefs[Keys.ACTIVE_PROFILE_ID] = id
        }
    }

    suspend fun setProxyMode(mode: ProxyMode) {
        context.appDataStore.edit { it[Keys.PROXY_MODE] = mode.name }
    }

    suspend fun setExternalBroadcastEnabled(enabled: Boolean): String {
        var token = ""
        context.appDataStore.edit { prefs ->
            prefs[Keys.EXTERNAL_BROADCAST_ENABLED] = enabled
            val existing = prefs[Keys.EXTERNAL_BROADCAST_TOKEN].orEmpty()
            token = if (enabled && existing.isEmpty()) {
                generateRandomToken().also { prefs[Keys.EXTERNAL_BROADCAST_TOKEN] = it }
            } else {
                existing
            }
        }
        AutomationReceiver.broadcastGateState = enabled
        return token
    }

    suspend fun regenerateBroadcastToken(): String {
        val next = generateRandomToken()
        context.appDataStore.edit { it[Keys.EXTERNAL_BROADCAST_TOKEN] = next }
        return next
    }

    suspend fun updateTunSettings(
        stack: TunStack,
        mtu: Int,
        enableIpv6: Boolean,
        bypassLan: Boolean
    ) {
        context.appDataStore.edit { prefs ->
            prefs[Keys.TUN_STACK] = stack.name
            prefs[Keys.TUN_MTU] = mtu
            prefs[Keys.ENABLE_IPV6] = enableIpv6
            prefs[Keys.BYPASS_LAN] = bypassLan
        }
    }

    suspend fun updateDnsSettings(enableOverride: Boolean, appendSystemDns: Boolean) {
        context.appDataStore.edit { prefs ->
            prefs[Keys.ENABLE_DNS_OVERRIDE] = enableOverride
            prefs[Keys.APPEND_SYSTEM_DNS] = appendSystemDns
        }
    }

    suspend fun updateRuleSettings(
        customDomesticDirect: Boolean,
        prependRules: List<String>,
        ruleProviderMirror: String
    ) {
        val trimmedMirror = ruleProviderMirror.trim()
        require(trimmedMirror.isEmpty() || trimmedMirror.startsWith("https://", ignoreCase = true)) {
            "镜像源前缀必须使用 https://"
        }
        val cleaned = prependRules
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        context.appDataStore.edit { prefs ->
            prefs[Keys.CUSTOM_DOMESTIC_DIRECT] = customDomesticDirect
            prefs[Keys.PREPEND_RULES] = cleaned
            prefs[Keys.RULE_PROVIDER_MIRROR] = trimmedMirror
        }
    }

    suspend fun updatePerAppSettings(mode: PerAppMode, packages: Set<String>) {
        context.appDataStore.edit { prefs ->
            prefs[Keys.PER_APP_MODE] = mode.name
            prefs[Keys.PER_APP_PACKAGES] = packages
        }
    }

    suspend fun setAutoUpdateOnConnect(enabled: Boolean) {
        context.appDataStore.edit { it[Keys.AUTO_UPDATE_ON_CONNECT] = enabled }
    }

    suspend fun setBootAutoResume(enabled: Boolean) {
        context.appDataStore.edit { it[Keys.BOOT_AUTO_RESUME] = enabled }
    }

    suspend fun setUnifiedDelay(enabled: Boolean) {
        context.appDataStore.edit { it[Keys.UNIFIED_DELAY] = enabled }
    }

    suspend fun setEnforceTlsVerify(enabled: Boolean) {
        context.appDataStore.edit { it[Keys.ENFORCE_TLS_VERIFY] = enabled }
    }

    // Restores portable routing/TUN/per-app preferences without overwriting device-local broadcast tokens.
    suspend fun importSettingsSnapshot(snapshot: BackupSettingsPayload) {
        val cleanedRules = snapshot.prependRules
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        val sanitizedMirror = snapshot.ruleProviderMirror.trim().let { raw ->
            if (raw.isEmpty() || raw.startsWith("https://", ignoreCase = true)) raw else ""
        }
        context.appDataStore.edit { prefs ->
            prefs[Keys.PROXY_MODE] = snapshot.proxyMode.name
            prefs[Keys.TUN_STACK] = snapshot.tunStack.name
            prefs[Keys.TUN_MTU] = snapshot.tunMtu.coerceIn(1280, 9000)
            prefs[Keys.ENABLE_IPV6] = snapshot.enableIpv6
            prefs[Keys.BYPASS_LAN] = snapshot.bypassLan
            prefs[Keys.ENABLE_DNS_OVERRIDE] = snapshot.enableDnsOverride
            prefs[Keys.APPEND_SYSTEM_DNS] = snapshot.appendSystemDns
            prefs[Keys.CUSTOM_DOMESTIC_DIRECT] = snapshot.customDomesticDirect
            prefs[Keys.PREPEND_RULES] = cleanedRules
            prefs[Keys.PER_APP_MODE] = snapshot.perAppMode.name
            prefs[Keys.PER_APP_PACKAGES] = snapshot.perAppPackages
            prefs[Keys.AUTO_UPDATE_ON_CONNECT] = snapshot.autoUpdateOnConnect
            prefs[Keys.BOOT_AUTO_RESUME] = snapshot.bootAutoResume
            prefs[Keys.RULE_PROVIDER_MIRROR] = sanitizedMirror
            prefs[Keys.UNIFIED_DELAY] = snapshot.unifiedDelay
            prefs[Keys.ENFORCE_TLS_VERIFY] = snapshot.enforceTlsVerify
        }
    }

    private fun generateRandomToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
        if (raw.isNullOrBlank()) return fallback
        return enumValues<T>().firstOrNull { it.name == raw } ?: fallback
    }
}
