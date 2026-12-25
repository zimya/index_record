package com.melonhu.indexrecord.presentation

import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.bodyFormat
import com.melonhu.indexrecord.data.model.bodyPlainText
import com.melonhu.indexrecord.legacy.LegacyRecordCompat
import com.melonhu.indexrecord.markdown.MarkdownContentFormat

internal data class RecordHeaderPresentation(
    val title: String,
    val titleImage: String,
    val author: String,
    val authorHeadline: String,
    val starCount: Double
)

internal fun recordHeaderPresentation(record: RecordContent): RecordHeaderPresentation {
    val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
    val std = metadata.standard
    val authorHeadline = std?.authorHeadline
        ?: metadata.zhihu?.authorHeadline
        ?: metadata.coolapk?.let {
            listOfNotNull(
                it.deviceTitle.takeIf { d -> d.isNotBlank() }?.let { d -> "来自 $d" },
                it.ttitle.takeIf { t -> t.isNotBlank() }?.let { t -> "#$t#" }
            ).joinToString(" · ")
        }.orEmpty()
    val starCount = std?.starRating
        ?: metadata.douban?.starCount
        ?: (metadata.coolapk?.ratingScore?.let { it / 2.0 } ?: 0.0)
    val titleImage = std?.coverUrl?.takeIf { it.isNotBlank() }
        ?: metadata.zhihu?.titleImage?.takeIf { it.isNotBlank() }
        ?: metadata.coolapk?.messageCover?.takeIf { it.isNotBlank() }
        ?: metadata.bilibili?.cover?.takeIf { it.isNotBlank() }
        ?: metadata.netease?.cover.orEmpty()
    return RecordHeaderPresentation(
        title = record.title,
        titleImage = titleImage,
        author = record.authorName.ifBlank { "作者未知" },
        authorHeadline = authorHeadline,
        starCount = starCount
    )
}

internal data class RecordBodyPresentation(
    val content: String,
    val contentFormat: MarkdownContentFormat,
    val enableMath: Boolean,
    val images: List<String> = emptyList()
)

internal fun recordBodyPresentation(record: RecordContent): RecordBodyPresentation {
    val format = record.bodyFormat()
    val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
    val stdImages = metadata.standard?.images.orEmpty()
    val images = if (stdImages.isNotEmpty()) {
        stdImages
    } else when (record.platform) {
        "bilibili" -> metadata.bilibili?.images.orEmpty()
        "netease" -> metadata.netease?.images.orEmpty()
        else -> emptyList()
    }
    return RecordBodyPresentation(record.content, format.renderingFormat, format.enableMath, images)
}

internal fun commentPlainText(record: RecordContent): String = record.bodyPlainText()

/**
 * Resolves a reference-only target record when the parent record has not been captured locally.
 * Reads declarative `_std.ref_target` first, falling back to LegacyRecordCompat for old Douban rows.
 */
internal fun resolveReferenceTarget(record: RecordContent, relation: RecordRelation): UniversalRecord? {
    val ref = PlatformMetadataAdapters(record.extraMetadata, record.platform).standard?.refTarget
    if (ref != null) {
        return UniversalRecord(
            platform = record.platform,
            recordType = ref.recordType,
            sourceApp = record.sourceApp,
            platformId = ref.platformId,
            title = ref.title,
            content = ref.subtitle.ifBlank { ref.title },
            extraMetadata = record.extraMetadata
        )
    }
    if (relation is RecordRelation.BelongsToSubject) {
        return LegacyRecordCompat.resolveLegacyReferenceTarget(record)
    }
    return null
}

/** Legacy alias retained for existing tests. */
internal fun doubanSubjectReference(record: RecordContent): UniversalRecord? =
    LegacyRecordCompat.resolveLegacyReferenceTarget(record)
