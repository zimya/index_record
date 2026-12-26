package com.melonhu.indexrecord.presentation

import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry

internal enum class HomeRecordGroupKind { ANSWERS, INTERESTS }

internal data class HomeRecordGroupPresentation(
    val target: RecordIdentity,
    val kind: HomeRecordGroupKind,
    val title: String,
    val typeLabel: String = "",
    val platform: String = target.platform,
    val badgeText: String = "",
    val showStatistics: Boolean = kind == HomeRecordGroupKind.ANSWERS
) {
    // Display text is not identity: renamed targets still group, same-named targets do not.
    fun sameGroupAs(other: HomeRecordGroupPresentation?): Boolean =
        other != null && target == other.target && kind == other.kind
}

/**
 * Platform-agnostic consecutive grouping policy driven by manifest `homeGroupKind`
 * and explicit `RecordRelation` / `_std` metadata (with LegacyRecordCompat fallback).
 */
internal fun homeRecordGroupPresentation(
    record: UniversalRecord,
    metadata: PlatformMetadataAdapters = PlatformMetadataAdapters(record.extraMetadata, record.platform)
): HomeRecordGroupPresentation? {
    val declaredKind = DynamicPlatformRegistry.homeGroupKindFor(record.platform, record.recordType)
    val kind = when (declaredKind.uppercase()) {
        "ANSWERS" -> HomeRecordGroupKind.ANSWERS
        "COLLECTION_ITEMS", "INTERESTS" -> HomeRecordGroupKind.INTERESTS
        else -> return null
    }
    val std = metadata.standard
    val platformName = PlatformCatalog.displayName(record.platform)

    return when (kind) {
        HomeRecordGroupKind.ANSWERS -> {
            val target = (record.directRelation() as? RecordRelation.AnswerToQuestion)?.target
                ?: metadata.zhihu?.questionTarget
                ?: return null
            val title = std?.groupTitle ?: record.title.ifBlank { "无标题" }
            val badge = std?.groupTypeLabel?.let { "$platformName · $it" }
                ?: PlatformCatalog.recordLabel(record.platform, record.recordType)
            HomeRecordGroupPresentation(
                target = target,
                kind = kind,
                title = title,
                platform = record.platform,
                badgeText = badge,
                showStatistics = true
            )
        }
        HomeRecordGroupKind.INTERESTS -> {
            val douban = metadata.douban
            val target = (record.directRelation() as? RecordRelation.BelongsToSubject)?.target
                ?: douban?.subjectTarget
                ?: return null
            val typeLabel = std?.groupTypeLabel ?: when (douban?.subjectType) {
                "movie" -> "电影短评"
                "book" -> "图书短评"
                "music" -> "音乐短评"
                "game" -> "游戏短评"
                "tv" -> "剧集短评"
                "drama" -> "舞台剧短评"
                else -> record.title.takeIf { it.contains("：") }?.substringBefore("：")?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: PlatformCatalog.typeLabel(record.platform, record.recordType)
            }
            val title = std?.groupTitle
                ?: douban?.subjectTitle?.trim()?.takeIf { it.isNotBlank() }
                ?: record.title.substringAfter("：").trim().ifBlank { "无标题" }
            HomeRecordGroupPresentation(
                target = target,
                kind = kind,
                title = title,
                typeLabel = typeLabel,
                platform = record.platform,
                badgeText = "$platformName · $typeLabel",
                showStatistics = false
            )
        }
    }
}
