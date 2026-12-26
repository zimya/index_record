package com.melonhu.indexrecord.presentation

import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.RecordRole

/** Presentation identities only: never write these keys back to recordType. */
object RecordContentPolicy {
    private val primaryTypesByPlatform: Map<String, List<String>> = mapOf(
        "zhihu" to listOf("question", "answer", "article", "pin"),
        "douban" to listOf("topic", "review", "interest", "subject", "feed", "note"),
        "tieba" to listOf("lou"),
        "twitter" to listOf("tweet"),
        "weibo" to listOf("status"),
        "threads" to listOf("thread"),
        "reddit" to listOf("post"),
        "coolapk" to listOf("feed", "rating", "feedArticle", "question", "answer"),
        "hupu" to listOf("post"),
        "xiaoheihe" to listOf("post"),
        "bluesky" to listOf("post"),
        "nga" to listOf("post"),
        "bilibili" to listOf("video", "opus"),
        "netease" to listOf("song", "playlist", "album", "program")
    )

    private val secondaryTypesByPlatform: Map<String, List<String>> = mapOf(
        "zhihu" to listOf("comment"),
        "douban" to listOf("comment"),
        "tieba" to listOf("floor", "comment"),
        "twitter" to listOf("comment"),
        "weibo" to listOf("comment"),
        "threads" to listOf("comment"),
        "reddit" to listOf("comment"),
        "coolapk" to listOf("comment"),
        "hupu" to listOf("comment"),
        "xiaoheihe" to listOf("comment"),
        "bluesky" to listOf("comment"),
        "nga" to listOf("comment"),
        "bilibili" to listOf("comment"),
        "netease" to listOf("comment")
    )

    fun isPrimaryContent(platform: String, recordType: String): Boolean {
        DynamicPlatformRegistry.recordTypeDescriptor(platform, recordType)?.let {
            return it.resolvedRole == RecordRole.PRIMARY
        }
        return recordType in primaryTypesByPlatform[platform].orEmpty()
    }

    fun isPrimaryContent(record: UniversalRecord): Boolean {
        DynamicPlatformRegistry.recordTypeDescriptor(record.platform, record.recordType)?.let {
            return it.resolvedRole == RecordRole.PRIMARY
        }
        // Honor self-describing `_std.record_role` persisted by plugins so imported or uninstalled
        // third-party plugin records remain visible on Home even without their manifest cached.
        if (record.extraMetadata.contains("\"record_role\"")) {
            val declared = runCatching {
                com.google.gson.JsonParser.parseString(record.extraMetadata).asJsonObject
                    .getAsJsonObject("_std")
                    ?.get("record_role")
                    ?.takeIf { it.isJsonPrimitive }
                    ?.asString
                    ?.trim()
                    ?.uppercase()
            }.getOrNull()
            if (declared == RecordRole.PRIMARY.name) return true
            if (declared == RecordRole.SECONDARY.name) return false
        }
        return record.recordType in primaryTypesByPlatform[record.platform].orEmpty()
    }

    /**
     * Exact `(recordType -> platforms)` map guaranteed to be SECONDARY for the active registry
     * snapshot, used to push default Home filtering down into ObjectBox without dropping
     * self-describing `_std.record_role` records from uninstalled third-party plugins.
     */
    fun secondaryPlatformsByType(
        snapshot: DynamicPlatformRegistry.Snapshot = DynamicPlatformRegistry.current
    ): Map<String, Set<String>> {
        val result = LinkedHashMap<String, LinkedHashSet<String>>()
        for ((platform, types) in secondaryTypesByPlatform) {
            for (type in types) {
                val dynamic = snapshot.recordTypeDescriptor(platform, type)
                if (dynamic == null || dynamic.resolvedRole == RecordRole.SECONDARY) {
                    result.getOrPut(type) { LinkedHashSet() }.add(platform)
                }
            }
        }
        for ((platform, descriptor) in snapshot.platformsById) {
            for (rt in descriptor.recordTypes) {
                if (rt.resolvedRole == RecordRole.SECONDARY) {
                    result.getOrPut(rt.type) { LinkedHashSet() }.add(platform)
                }
            }
        }
        for ((platform, descriptor) in snapshot.cachedPlatformsById) {
            if (platform in snapshot.platformsById) continue
            for (rt in descriptor.recordTypes) {
                if (rt.resolvedRole == RecordRole.SECONDARY) {
                    result.getOrPut(rt.type) { LinkedHashSet() }.add(platform)
                }
            }
        }
        return result
    }

    /** Returns the platform entry types included in statistics for the current scope setting. */
    fun statsRecordTypes(platform: String, includeRepliesAndComments: Boolean): List<String> {
        val dynamic = DynamicPlatformRegistry.current.descriptor(platform)
        if (dynamic != null && dynamic.recordTypes.isNotEmpty()) {
            val primary = dynamic.recordTypes.filter { it.resolvedRole == RecordRole.PRIMARY }.map { it.type }
            if (!includeRepliesAndComments) return primary
            val secondary = dynamic.recordTypes.filter { it.resolvedRole == RecordRole.SECONDARY }.map { it.type }
            return (primary + secondary).distinct()
        }
        val primary = primaryTypesByPlatform[platform].orEmpty()
        if (!includeRepliesAndComments) return primary
        return primary + secondaryTypesByPlatform[platform].orEmpty()
    }

    fun isEligibleForHome(record: UniversalRecord, includeSecondary: Boolean): Boolean =
        includeSecondary || isPrimaryContent(record)

    fun filterTypeKey(record: UniversalRecord): String = filterTypeKey(record.platform, record.recordType)

    fun filterTypeKey(platform: String, recordType: String): String = "$platform:$recordType"

    fun platformFromFilterTypeKey(key: String): String {
        if (':' in key) return key.substringBefore(':')
        return when (key) {
            "question", "answer", "article", "pin" -> "zhihu"
            "topic", "review", "interest", "subject", "note" -> "douban"
            "post" -> "reddit"
            "lou", "floor" -> "tieba"
            "thread" -> "threads"
            "tweet" -> "twitter"
            "status" -> "weibo"
            "feed", "rating", "feedArticle" -> "coolapk"
            "video", "opus" -> "bilibili"
            "song", "playlist", "album", "program" -> "netease"
            else -> key
        }
    }

    fun filterTypeLabel(record: UniversalRecord): String = filterTypeLabel(filterTypeKey(record))

    fun filterTypeLabel(key: String): String {
        // Preserve labels for legacy callers; new homepage options always use qualified keys.
        if (':' !in key) return PlatformCatalog.filterTypeLabel(key)
        val platform = key.substringBefore(':')
        val type = key.substringAfter(':')
        val name = PlatformCatalog.displayName(platform)
        val label = PlatformCatalog.typeLabel(platform, type)
        return "$name$label"
    }

    fun sourceApp(record: UniversalRecord): String = record.sourceApp?.takeIf { it.isNotBlank() }
        ?: PlatformCatalog.defaultPackage(record.platform)
}
