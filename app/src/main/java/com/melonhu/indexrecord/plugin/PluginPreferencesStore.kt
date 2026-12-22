package com.melonhu.indexrecord.plugin

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Persists per-plugin enabled state, trust/Root approvals, declarative settings,
 * custom repository sources, and cached PlatformDescriptors (so uninstalled plugins'
 * archived records still render their names, colors, and types).
 */
object PluginPreferencesStore {
    private const val PREFS_NAME = "plugin_system_prefs"
    private const val KEY_REPO_SOURCES = "repo_sources_json"
    private const val KEY_DESCRIPTOR_CACHE = "platform_descriptor_cache_json"

    private val gson = Gson()
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun ready(): SharedPreferences? = if (::prefs.isInitialized) prefs else null

    fun isPluginEnabled(pluginId: String, defaultEnabled: Boolean): Boolean =
        ready()?.getBoolean("enabled:$pluginId", defaultEnabled) ?: defaultEnabled

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        ready()?.edit()?.putBoolean("enabled:$pluginId", enabled)?.apply()
    }

    fun isRootPullAuthorized(pluginId: String, defaultAuthorized: Boolean): Boolean =
        ready()?.getBoolean("root_auth:$pluginId", defaultAuthorized) ?: defaultAuthorized

    fun setRootPullAuthorized(pluginId: String, authorized: Boolean) {
        ready()?.edit()?.putBoolean("root_auth:$pluginId", authorized)?.apply()
    }

    /**
     * Tracks the exact sorted set of target packages + signing cert that the user approved.
     * If a plugin upgrades and adds a new targetPackage or changes signature, trust resets.
     */
    fun isTrustConfirmed(pluginId: String, certSha256: String, targetPackages: List<String>, official: Boolean): Boolean {
        if (official) return true
        val stored = ready()?.getString("trust_sig:$pluginId", null) ?: return false
        return stored == trustFingerprint(certSha256, targetPackages)
    }

    fun confirmTrust(pluginId: String, certSha256: String, targetPackages: List<String>) {
        ready()?.edit()?.putString("trust_sig:$pluginId", trustFingerprint(certSha256, targetPackages))?.apply()
    }

    private fun trustFingerprint(certSha256: String, targetPackages: List<String>): String =
        "$certSha256|${targetPackages.sorted().joinToString(",")}"

    fun getPluginSettings(pluginId: String, manifest: PluginManifest): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val store = ready()
        for (setting in manifest.settings) {
            val stored = store?.getString("setting:$pluginId:${setting.key}", null)
            result[setting.key] = stored ?: setting.defaultValue
        }
        return result
    }

    fun getPluginSetting(pluginId: String, key: String, defaultValue: String): String =
        ready()?.getString("setting:$pluginId:$key", defaultValue) ?: defaultValue

    fun setPluginSetting(pluginId: String, key: String, value: String) {
        ready()?.edit()?.putString("setting:$pluginId:$key", value)?.apply()
    }

    fun getRepoSources(): List<PluginRepoSource> {
        val raw = ready()?.getString(KEY_REPO_SOURCES, null)
        if (raw.isNullOrBlank()) return defaultRepoSources()
        val type = object : TypeToken<List<PluginRepoSource>>() {}.type
        val parsed = runCatching { gson.fromJson<List<PluginRepoSource>>(raw, type) }.getOrNull()
        if (parsed.isNullOrEmpty()) return defaultRepoSources()
        var migrated = false
        val normalized = parsed.map { src ->
            if (src.official && src.url == PluginProtocol.LEGACY_OFFICIAL_REPO_URL) {
                migrated = true
                src.copy(url = PluginProtocol.DEFAULT_OFFICIAL_REPO_URL)
            } else {
                src
            }
        }
        if (migrated) saveRepoSources(normalized)
        return normalized
    }

    fun saveRepoSources(sources: List<PluginRepoSource>) {
        ready()?.edit()?.putString(KEY_REPO_SOURCES, gson.toJson(sources))?.apply()
    }

    fun defaultRepoSources(): List<PluginRepoSource> = listOf(
        PluginRepoSource(
            id = "official",
            name = "官方插件源",
            url = PluginProtocol.DEFAULT_OFFICIAL_REPO_URL,
            official = true,
            enabled = true
        )
    )

    fun loadCachedPlatformDescriptors(): Map<String, PlatformDescriptor> {
        val raw = ready()?.getString(KEY_DESCRIPTOR_CACHE, null) ?: return emptyMap()
        val type = object : TypeToken<Map<String, PlatformDescriptor>>() {}.type
        return runCatching { gson.fromJson<Map<String, PlatformDescriptor>>(raw, type) }.getOrDefault(emptyMap())
    }

    fun cachePlatformDescriptors(descriptors: List<PlatformDescriptor>) {
        val store = ready() ?: return
        if (descriptors.isEmpty()) return
        val merged = loadCachedPlatformDescriptors().toMutableMap()
        for (d in descriptors) {
            if (d.platformId.isNotBlank()) merged[d.platformId] = d
        }
        store.edit().putString(KEY_DESCRIPTOR_CACHE, gson.toJson(merged)).apply()
    }

    fun getObservedScopes(pluginId: String): Set<String> =
        ready()?.getStringSet("observed_scopes:$pluginId", null)?.toSet().orEmpty()

    fun getObservedFramework(pluginId: String): String =
        ready()?.getString("observed_fw:$pluginId", null).orEmpty()

    fun recordObservedScope(pluginId: String, targetPackage: String, frameworkName: String? = null): Boolean {
        val store = ready() ?: return false
        if (pluginId.isBlank() || targetPackage.isBlank()) return false
        val current = store.getStringSet("observed_scopes:$pluginId", null)?.toMutableSet() ?: HashSet()
        val added = current.add(targetPackage)
        val editor = store.edit()
        if (added) {
            editor.putStringSet("observed_scopes:$pluginId", current)
        }
        if (!frameworkName.isNullOrBlank()) {
            editor.putString("observed_fw:$pluginId", frameworkName.trim())
        }
        if (added || !frameworkName.isNullOrBlank()) {
            editor.apply()
        }
        return added
    }
}
