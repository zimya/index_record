package com.melonhu.indexrecord.presentation

import com.melonhu.indexrecord.data.model.UniversalRecord

private const val MAX_HOME_PREVIEW_CHARS = 400

/**
 * Lightweight, precomputed Home card model that retains only visible fields and drops
 * full body/extraMetadata strings immediately after loading a page on Dispatchers.IO.
 */
internal data class HomeRecordSummary(
    val id: Long,
    val platform: String,
    val recordType: String,
    val captureTime: Long,
    val presentation: RecordListPresentation,
    val group: HomeRecordGroupPresentation?
)

internal data class HomeRecordPage(
    val items: List<HomeRecordSummary>,
    val nextRawOffset: Long,
    val hasMore: Boolean
)

internal fun toHomeRecordSummary(record: UniversalRecord): HomeRecordSummary {
    val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
    val rawPresentation = recordListPresentation(record, "", metadata)
    val presentation = if (rawPresentation.preview.length > MAX_HOME_PREVIEW_CHARS) {
        rawPresentation.copy(preview = rawPresentation.preview.take(MAX_HOME_PREVIEW_CHARS))
    } else {
        rawPresentation
    }
    return HomeRecordSummary(
        id = record.id,
        platform = record.platform,
        recordType = record.recordType,
        captureTime = record.captureTime,
        presentation = presentation,
        group = homeRecordGroupPresentation(record, metadata)
    )
}
