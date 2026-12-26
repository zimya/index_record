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
        val imageRules: List<ImageRuleDescriptor> = emptyList(),
        val recordTypeIndex: Map<String, Map<String, RecordTypeDescriptor>> = buildRecordTypeIndex(
            platformsById,
            cachedPlatformsById
        )
    ) {
        val activeTargetPackages: List<String> = packageToPluginIds.keys.toList()

        fun descriptor(platformId: String): PlatformDescriptor? =
            platformsById[platformId] ?: cachedPlatformsById[platformId]

        fun recordTypeDescriptor(platformId: String, recordType: String): RecordTypeDescriptor? =
            recordTypeIndex[platformId]?.get(recordType)
    }

    private fun buildRecordTypeIndex(
        platformsById: Map<String, PlatformDescriptor>,
        cachedPlatformsById: Map<String, PlatformDescriptor>
    ): Map<String, Map<String, RecordTypeDescriptor>> {
        val index = HashMap<String, Map<String, RecordTypeDescriptor>>(
            platformsById.size + cachedPlatformsById.size
        )
        fun indexPlatform(id: String, desc: PlatformDescriptor) {
            val map = LinkedHashMap<String, RecordTypeDescriptor>(desc.recordTypes.size)
            for (rt in desc.recordTypes) {
                map.putIfAbsent(rt.type, rt)
            }
            index[id] = map
        }
        for ((id, desc) in cachedPlatformsById) indexPlatform(id, desc)
        for ((id, desc) in platformsById) indexPlatform(id, desc)
        return index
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

        // Enabled plugins take precedence. Order non-native/official plugins before native/secondary
        // ones so shared platformIds (e.g. bilibili + piliplus) preserve primary defaultPackage.
        val orderedActive = active.sortedWith(
            compareBy<InstalledPlugin>(
                { it.trustLevel != PluginTrustLevel.OFFICIAL },
                { it.manifest.capabilities.requiresNativeHook },
                { it.pluginId }
            )
        )
        for (plugin in orderedActive) {
            for (platform in plugin.manifest.platforms) {
                val existing = byId[platform.platformId]
                byId[platform.platformId] = if (existing == null) {
                    platform
                } else {
                    mergePlatformDescriptors(existing, platform)
                }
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
        current.recordTypeDescriptor(platformId, recordType)

    fun layoutTemplateFor(platformId: String, recordType: String): LayoutTemplate {
        val desc = recordTypeDescriptor(platformId, recordType)
        if (desc != null && desc.layoutTemplate.isNotBlank()) {
            return desc.resolvedLayout
        }
        return com.melonhu.indexrecord.legacy.LegacyRecordCompat.inferLayoutTemplate(platformId, recordType)
    }

    fun relatedFilterTabsFor(platformId: String): List<RelatedFilterTabDescriptor> {
        val tabs = current.descriptor(platformId)?.relatedFilterTabs.orEmpty()
        if (tabs.isNotEmpty()) return tabs
        return com.melonhu.indexrecord.legacy.LegacyRecordCompat.resolveLegacyRelatedTabs(platformId)
    }

    fun homeGroupKindFor(platformId: String, recordType: String): String {
        val declared = recordTypeDescriptor(platformId, recordType)?.homeGroupKind.orEmpty().trim()
        if (declared.isNotEmpty()) return declared
        return com.melonhu.indexrecord.legacy.LegacyRecordCompat.resolveLegacyHomeGroupKind(platformId, recordType)
    }

    fun badgeColorsFor(platformId: String): Pair<Long, Long>? {
        val snap = current
        val resolved = snap.packageToPlatformId[platformId] ?: platformId
        val desc = snap.descriptor(resolved)
        if (desc != null && desc.badgeBgColor.isNotBlank() && desc.badgeTextColor.isNotBlank()) {
            val bg = parseHexArgb(desc.badgeBgColor)
            val fg = parseHexArgb(desc.badgeTextColor)
            if (bg != null && fg != null) return bg to fg
        }
        return com.melonhu.indexrecord.legacy.LegacyRecordCompat.resolveLegacyBadgeColors(platformId)
    }

    private fun parseHexArgb(raw: String): Long? {
        val hex = raw.trim().removePrefix("#")
        if (hex.length != 6 && hex.length != 8) return null
        val parsed = hex.toLongOrNull(16) ?: return null
        return if (hex.length == 6) (0xFF000000L or parsed) else parsed
    }

    fun allKnownPlatformIds(): List<String> =
        (current.platformsById.keys + current.cachedPlatformsById.keys).distinct()
}
