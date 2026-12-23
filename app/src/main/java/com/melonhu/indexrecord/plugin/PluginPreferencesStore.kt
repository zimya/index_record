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
    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs == null) {
                prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }
        }
    }

    private fun ready(): SharedPreferences? = prefs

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
        val parsed = runCatching {
            val type = TypeToken.getParameterized(List::class.java, PluginRepoSource::class.java).type
            gson.fromJson<List<PluginRepoSource>>(raw, type)
        }.getOrNull()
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

    @Synchronized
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
        return runCatching {
            val type = TypeToken.getParameterized(
                Map::class.java,
                String::class.java,
                PlatformDescriptor::class.java
            ).type
            gson.fromJson<Map<String, PlatformDescriptor>>(raw, type)
        }.getOrNull().orEmpty()
    }

    @Synchronized
    fun cachePlatformDescriptors(descriptors: List<PlatformDescriptor>) {
        val store = ready() ?: return
        if (descriptors.isEmpty()) return
        val merged = loadCachedPlatformDescriptors().toMutableMap()
        for (d in descriptors) {
            if (d.platformId.isBlank()) continue
            val existing = merged[d.platformId]
            merged[d.platformId] = if (existing == null) d else mergePlatformDescriptors(existing, d)
        }
        store.edit().putString(KEY_DESCRIPTOR_CACHE, gson.toJson(merged)).apply()
    }

    fun getObservedScopes(pluginId: String): Set<String> =
        ready()?.getStringSet("observed_scopes:$pluginId", null)?.toSet().orEmpty()

    fun getObservedFramework(pluginId: String): String =
        ready()?.getString("observed_fw:$pluginId", null).orEmpty()

    @Synchronized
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

    @Synchronized
    fun replaceObservedScopes(pluginId: String, scopes: Set<String>, frameworkName: String? = null) {
        val store = ready() ?: return
        if (pluginId.isBlank()) return
        val editor = store.edit()
        if (scopes.isEmpty()) {
            editor.remove("observed_scopes:$pluginId")
        } else {
            editor.putStringSet("observed_scopes:$pluginId", HashSet(scopes))
        }
        if (!frameworkName.isNullOrBlank()) {
            editor.putString("observed_fw:$pluginId", frameworkName.trim())
        }
        editor.apply()
    }

    @Synchronized
    fun clearObservedState(pluginId: String) {
        val store = ready() ?: return
        if (pluginId.isBlank()) return
        store.edit()
            .remove("observed_scopes:$pluginId")
            .remove("observed_fw:$pluginId")
            .apply()
    }
}

internal fun mergePlatformDescriptors(
    existing: PlatformDescriptor,
    incoming: PlatformDescriptor
): PlatformDescriptor {
    val mergedTargets = LinkedHashMap<String, TargetPackageDescriptor>()
    existing.targetPackages.forEach { if (it.packageName.isNotBlank()) mergedTargets[it.packageName] = it }
    incoming.targetPackages.forEach {
        if (it.packageName.isNotBlank()) mergedTargets.putIfAbsent(it.packageName, it)
    }

    val mergedTypes = LinkedHashMap<String, RecordTypeDescriptor>()
    existing.recordTypes.forEach { if (it.type.isNotBlank()) mergedTypes[it.type] = it }
    incoming.recordTypes.forEach {
        if (it.type.isNotBlank()) mergedTypes.putIfAbsent(it.type, it)
    }

    val mergedTabs = LinkedHashMap<String, RelatedFilterTabDescriptor>()
    existing.relatedFilterTabs.forEach { if (it.recordType.isNotBlank()) mergedTabs[it.recordType] = it }
    incoming.relatedFilterTabs.forEach {
        if (it.recordType.isNotBlank()) mergedTabs.putIfAbsent(it.recordType, it)
    }

    val mergedImageRules = LinkedHashMap<String, ImageRuleDescriptor>()
    existing.imageRules.forEach { if (it.hostSuffix.isNotBlank()) mergedImageRules[it.hostSuffix] = it }
    incoming.imageRules.forEach {
        if (it.hostSuffix.isNotBlank()) mergedImageRules.putIfAbsent(it.hostSuffix, it)
    }

    val mergedSchemes = (existing.deepLinkSchemes + incoming.deepLinkSchemes)
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
        .distinct()

    val mergedI18n = LinkedHashMap(existing.displayNameI18n)
    incoming.displayNameI18n.forEach { (k, v) -> if (v.isNotBlank()) mergedI18n.putIfAbsent(k, v) }

    return existing.copy(
        displayName = existing.displayName.ifBlank { incoming.displayName },
        displayNameI18n = mergedI18n,
        brandColor = existing.brandColor.ifBlank { incoming.brandColor },
        badgeBgColor = existing.badgeBgColor.ifBlank { incoming.badgeBgColor },
        badgeTextColor = existing.badgeTextColor.ifBlank { incoming.badgeTextColor },
        defaultPackage = existing.defaultPackage.ifBlank { incoming.defaultPackage },
        targetPackages = mergedTargets.values.toList(),
        recordTypes = mergedTypes.values.toList(),
        relatedFilterTabs = mergedTabs.values.toList(),
        imageRules = mergedImageRules.values.toList(),
        deepLinkSchemes = mergedSchemes.ifEmpty { listOf("https", "http") }
    )
}
