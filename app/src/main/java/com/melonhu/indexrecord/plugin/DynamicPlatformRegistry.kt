package com.melonhu.indexrecord.plugin

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runtime registry merging enabled plugins' manifests + cached descriptors for previously
 * installed plugins. Drives PlatformCatalog, RecordContentPolicy, PlatformImageInterceptor,
 * Color theming, and sync routing without hardcoding platforms in the main app.
 */
object DynamicPlatformRegistry {
    data class Snapshot(
        val activePlugins: List<InstalledPlugin> = emptyList(),
        val platformsById: Map<String, PlatformDescriptor> = emptyMap(),
        val cachedPlatformsById: Map<String, PlatformDescriptor> = emptyMap(),
        val packageToPlatformId: Map<String, String> = emptyMap(),
        val packageLabels: Map<String, String> = emptyMap(),
        val packageToPluginIds: Map<String, List<String>> = emptyMap(),
        val imageRules: List<ImageRuleDescriptor> = emptyList()
    ) {
        val activeTargetPackages: List<String> = packageToPluginIds.keys.toList()

        fun descriptor(platformId: String): PlatformDescriptor? =
            platformsById[platformId] ?: cachedPlatformsById[platformId]
    }

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    val current: Snapshot get() = _snapshot.value

    fun update(
        installedPlugins: List<InstalledPlugin>,
        cachedPlatforms: Map<String, PlatformDescriptor> = PluginPreferencesStore.loadCachedPlatformDescriptors()
    ) {
        val active = installedPlugins.filter {
            it.enabled && it.trustConfirmed && it.protocolCompatible
        }
        val byId = LinkedHashMap<String, PlatformDescriptor>()
        val pkgToPlatform = LinkedHashMap<String, String>()
        val pkgLabels = LinkedHashMap<String, String>()
        val pkgToPlugins = LinkedHashMap<String, MutableList<String>>()
        val rules = ArrayList<ImageRuleDescriptor>()

        // Populate cached labels first so uninstalled plugins' records remain legible.
        for ((id, desc) in cachedPlatforms) {
            for (target in desc.targetPackages) {
                pkgToPlatform.putIfAbsent(target.packageName, id)
                if (target.label.isNotBlank()) pkgLabels.putIfAbsent(target.packageName, target.label)
            }
        }

        // Enabled plugins take precedence.
        for (plugin in active) {
            for (platform in plugin.manifest.platforms) {
                byId[platform.platformId] = platform
                rules.addAll(platform.imageRules)
                for (target in platform.targetPackages) {
                    pkgToPlatform[target.packageName] = platform.platformId
                    if (target.label.isNotBlank()) {
                        pkgLabels[target.packageName] = target.label
                    } else if (platform.displayName.isNotBlank()) {
                        pkgLabels.putIfAbsent(target.packageName, platform.displayName)
                    }
                    pkgToPlugins.getOrPut(target.packageName) { mutableListOf() }.add(plugin.pluginId)
                }
            }
        }

        _snapshot.value = Snapshot(
            activePlugins = active,
            platformsById = byId,
            cachedPlatformsById = cachedPlatforms,
            packageToPlatformId = pkgToPlatform,
            packageLabels = pkgLabels,
            packageToPluginIds = pkgToPlugins.mapValues { it.value.distinct() },
            imageRules = rules
        )
    }

    fun findActivePluginForId(pluginId: String): InstalledPlugin? =
        current.activePlugins.firstOrNull { it.pluginId == pluginId }

    fun findActivePluginsForHostPackage(hostApp: String): List<InstalledPlugin> {
        val ids = current.packageToPluginIds[hostApp].orEmpty()
        return ids.mapNotNull { id -> current.activePlugins.firstOrNull { it.pluginId == id } }
    }

    fun allowedCallerPackages(mainAppPackage: String): Set<String> {
        val snap = current
        val allowed = LinkedHashSet<String>()
        allowed.add(mainAppPackage)
        allowed.addAll(snap.activeTargetPackages)
        snap.activePlugins.forEach { allowed.add(it.packageName) }
        return allowed
    }

    fun recordTypeDescriptor(platformId: String, recordType: String): RecordTypeDescriptor? =
        current.descriptor(platformId)?.recordTypes?.firstOrNull { it.type == recordType }

    fun allKnownPlatformIds(): List<String> =
        (current.platformsById.keys + current.cachedPlatformsById.keys).distinct()
}
