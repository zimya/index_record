package com.melonhu.indexrecord.logic.export

import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal data class BackupManifest(
    val format: String,
    val version: Int,
    val exportedAt: Long,
    val appVersionName: String,
    val appVersionCode: Int,
    val recordsCount: Long,
    val snapshotsCount: Long,
    val rawDataCount: Long,
    val archiveId: String? = null,
    val previousArchiveId: String? = null
)

/**
 * 备份归档（全量/增量导出与导入）共享的格式常量与编解码契约。
 * 保持纯 JVM 依赖，供 logic/export 与 DatabaseBackup 共用。
 */
internal object BackupArchiveFormat {
    const val ARCHIVE_FORMAT = "index_record_backup"
    const val ARCHIVE_VERSION = 1
    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_RECORDS = "records.jsonl"
    const val ENTRY_SNAPSHOTS = "snapshots.jsonl"
    const val ENTRY_RAW_DATA = "raw_data.jsonl"

    fun isDataEntry(name: String): Boolean =
        name == ENTRY_RECORDS || name == ENTRY_SNAPSHOTS || name == ENTRY_RAW_DATA

    fun encodeManifest(
        exportedAt: Long,
        appVersionName: String,
        appVersionCode: Int,
        recordsCount: Long,
        snapshotsCount: Long,
        rawDataCount: Long,
        incremental: Boolean? = null,
        base: BackupCursor? = null,
        archiveId: String? = null
    ): String = JsonObject().apply {
        addProperty("format", ARCHIVE_FORMAT)
        addProperty("version", ARCHIVE_VERSION)
        addProperty("exportedAt", exportedAt)
        addProperty("appVersionName", appVersionName)
        addProperty("appVersionCode", appVersionCode)
        addProperty("recordsCount", recordsCount)
        addProperty("snapshotsCount", snapshotsCount)
        addProperty("rawDataCount", rawDataCount)
        if (incremental != null) {
            addProperty("mode", if (incremental) "incremental" else "full")
        }
        archiveId?.let { addProperty("archiveId", it) }
        if (base != null) {
            addProperty("previousArchiveId", base.archiveId)
            addProperty("baseRecordMark", base.recordMark)
            addProperty("baseSnapshotMark", base.snapshotMark)
            addProperty("previousExportAt", base.lastExportAt)
        }
    }.toString()

    fun parseManifest(text: String): BackupManifest {
        val json = JsonParser.parseString(text).asJsonObject
        // Keep missing or malformed counts distinct from a legitimate empty archive.
        fun count(key: String): Long = json.get(key)?.takeIf {
            it.isJsonPrimitive && it.asJsonPrimitive.isNumber
        }?.asString?.toLongOrNull() ?: -1L
        return BackupManifest(
            format = json.get("format")?.asString.orEmpty(),
            version = count("version").takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: -1,
            exportedAt = json.get("exportedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
            appVersionName = json.get("appVersionName")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            appVersionCode = json.get("appVersionCode")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0,
            recordsCount = count("recordsCount"),
            snapshotsCount = count("snapshotsCount"),
            rawDataCount = count("rawDataCount"),
            archiveId = json.get("archiveId")?.asString,
            previousArchiveId = json.get("previousArchiveId")?.asString
        )
    }

    /** 字段集合与 data/model/RecordSnapshot.encodeSnapshotRecord 逐字对应，导入端可直接解码。 */
    fun encodeRecord(record: ExportRecord): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("id", record.id)
        if (record.modifiedAt > 0) addProperty("modifiedAt", record.modifiedAt)
        addProperty("platform", record.platform)
        addProperty("recordType", record.recordType)
        addProperty("sourceApp", record.sourceApp)
        addProperty("platformId", record.platformId)
        addProperty("title", record.title)
        addProperty("content", record.content)
        addProperty("authorId", record.authorId)
        addProperty("authorName", record.authorName)
        addProperty("authorAvatar", record.authorAvatar)
        addProperty("sourceUrl", record.sourceUrl)
        addProperty("parentId", record.parentId)
        addProperty("publishTime", record.publishTime)
        addProperty("captureTime", record.captureTime)
        addProperty("extraMetadata", record.extraMetadata)
        addProperty("contentFormat", record.contentFormat)
        record.canonicalId?.takeIf { it.isNotBlank() }?.let { addProperty("canonicalId", it) }
        record.rootId?.takeIf { it.isNotBlank() }?.let { addProperty("rootId", it) }
        record.relationKind?.takeIf { it.isNotBlank() }?.let { addProperty("relationKind", it) }
    }.toString()

    fun encodeSnapshot(snapshot: ExportSnapshot): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("key", snapshot.key)
        addProperty("platform", snapshot.platform)
        addProperty("identityId", snapshot.identityId)
        addProperty("captureTime", snapshot.captureTime)
        addProperty("legacy", snapshot.legacy)
        addProperty("recordJson", snapshot.recordJson)
    }.toString()

    fun encodeRawData(raw: ExportRawData): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("url", raw.url)
        addProperty("json", raw.json)
        addProperty("hostApp", raw.hostApp)
        addProperty("timestamp", raw.timestamp)
        addProperty("isParsed", raw.isParsed)
        raw.eventId?.let { addProperty("eventId", it) }
        raw.pluginId?.takeIf { it.isNotBlank() }?.let { addProperty("pluginId", it) }
        raw.contentType?.takeIf { it.isNotBlank() }?.let { addProperty("contentType", it) }
        raw.payloadEncoding?.takeIf { it.isNotBlank() }?.let { addProperty("payloadEncoding", it) }
    }.toString()

    fun validateSnapshotRecordJson(recordJson: String) =
        com.melonhu.indexrecord.data.model.decodeSnapshotRecord(recordJson).also {
            require(it.platform.isNotBlank() && it.platformId.isNotBlank() && it.recordType.isNotBlank())
            require(RecordBodyFormats.isKnown(it.contentFormat))
        }
}
