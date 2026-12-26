package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.melonhu.indexrecord.logic.WordCountUtils
import com.melonhu.indexrecord.logic.ZhihuQuestionHelpers
import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index
import io.objectbox.annotation.Unique
import java.io.StringReader

/** Append-only capture payload. The current index's IDs and completion writes do not own this row. */
@Entity
data class RecordSnapshot(
    @Id var id: Long = 0,
    @Unique var key: String = "",
    @Index var platform: String = "",
    @Index var identityId: String = "",
    var captureTime: Long = 0,
    var legacy: Boolean = false,
    var recordJson: String = ""
)

internal fun recordSnapshot(key: String, record: UniversalRecord, legacy: Boolean = false): RecordSnapshot =
    RecordSnapshot(
        key = key, platform = record.identity.platform, identityId = record.identity.contentId,
        captureTime = record.captureTime, legacy = legacy, recordJson = encodeSnapshotRecord(record)
    )

/** Explicit wire names: never reflect on UniversalRecord fields, which R8 may rename. */
internal fun encodeSnapshotRecord(record: UniversalRecord): String = JsonObject().apply {
    addProperty("version", 1)
    addProperty("id", record.id)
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

internal fun RecordSnapshot.toRecord(): UniversalRecord = decodeSnapshotRecord(recordJson)

// Gson's asString/asLong/asBoolean also coerce other JSON types. A malformed
// snapshot must fail before import, including values the streaming stats reader rejects.
internal fun JsonObject.requiredText(key: String): String {
    val value = get(key)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Invalid string field $key" }
    return value.asString
}

internal fun JsonObject.requiredLong(key: String): Long {
    val value = get(key)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "Invalid number field $key" }
    return value.asString.toLong()
}

internal fun JsonObject.requiredBoolean(key: String): Boolean {
    val value = get(key)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "Invalid boolean field $key" }
    return value.asBoolean
}

internal fun decodeSnapshotRecord(recordJson: String): UniversalRecord {
    val json = JsonParser.parseString(recordJson).asJsonObject
    require(json.requiredLong("version") == 1L) { "Unsupported record snapshot version" }
    fun text(name: String): String = json.requiredText(name)
    fun optText(name: String): String? =
        json.get(name)?.takeUnless { it.isJsonNull }?.let { text(name) }?.takeIf { it.isNotBlank() }
    val extraMetadata = text("extraMetadata")
    var canonicalId = optText("canonicalId")
    var rootId = optText("rootId")
    var relationKind = optText("relationKind")
    if ((canonicalId == null || rootId == null || relationKind == null) && extraMetadata.contains("\"_std\"")) {
        runCatching {
            val std = JsonParser.parseString(extraMetadata).asJsonObject.getAsJsonObject("_std")
            if (std != null) {
                if (canonicalId == null) canonicalId = std.get("canonical_id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
                if (rootId == null) rootId = std.get("root_id")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
                if (relationKind == null) relationKind = std.get("relation_kind")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
            }
        }
    }
    return UniversalRecord(
        id = json.requiredLong("id"),
        modifiedAt = json.get("modifiedAt")?.let { json.requiredLong("modifiedAt") }?.also { require(it in 0 until Long.MAX_VALUE) } ?: 0,
        platform = text("platform"), recordType = text("recordType"),
        sourceApp = json.get("sourceApp")?.takeUnless { it.isJsonNull }?.let { text("sourceApp") },
        platformId = text("platformId"), title = text("title"), content = text("content"),
        authorId = text("authorId"), authorName = text("authorName"), authorAvatar = text("authorAvatar"),
        sourceUrl = text("sourceUrl"), parentId = text("parentId"),
        publishTime = json.requiredLong("publishTime"), captureTime = json.requiredLong("captureTime"),
        extraMetadata = extraMetadata, contentFormat = text("contentFormat"),
        canonicalId = canonicalId, rootId = rootId, relationKind = relationKind
    )
}

internal fun isAuxiliaryNoSnapshot(record: UniversalRecord): Boolean =
    isAuxiliaryNoSnapshotFields(
        platform = record.platform,
        recordType = record.recordType,
        sourceUrl = record.sourceUrl,
        extraMetadata = record.extraMetadata,
        content = record.content,
        authorId = record.authorId,
        authorName = record.authorName
    )

internal fun isAuxiliaryNoSnapshotFields(
    platform: String,
    recordType: String,
    sourceUrl: String,
    extraMetadata: String,
    content: String,
    authorId: String,
    authorName: String
): Boolean {
    if (extraMetadata.contains("NO_SNAPSHOT_AUXILIARY")) {
        val policy = runCatching {
            JsonParser.parseString(extraMetadata).asJsonObject
                .getAsJsonObject("_std")
                ?.get("merge_policy")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.trim()
                ?.uppercase()
        }.getOrNull()
        if (policy == "NO_SNAPSHOT_AUXILIARY") return true
    }
    return ZhihuQuestionHelpers.isAuxiliaryQuestion(
        platform = platform,
        recordType = recordType,
        sourceUrl = sourceUrl,
        extraMetadata = extraMetadata,
        content = content,
        authorId = authorId,
        authorName = authorName
    )
}

internal data class SnapshotStatsEntry(
    val platform: String,
    val recordType: String,
    val sourceApp: String?,
    val captureTime: Long,
    val wordCount: Long,
    val primary: Boolean = false
)

/**
 * Stream-parses only the fields needed for statistics and immediately counts words so neither
 * a Gson DOM tree nor large content/extraMetadata strings are retained in memory.
 */
internal fun decodeSnapshotStatsEntry(recordJson: String): SnapshotStatsEntry? {
    var version: Int? = null
    var platform: String? = null
    var recordType: String? = null
    var sourceApp: String? = null
    var title: String? = null
    var content: String? = null
    var captureTime: Long? = null
    var authorId: String? = null
    var authorName: String? = null
    var sourceUrl: String? = null
    var extraMetadata: String? = null

    val maybeDeclarativeAuxiliary = recordJson.contains("NO_SNAPSHOT_AUXILIARY")

    fun needsAuxiliaryFields(): Boolean =
        maybeDeclarativeAuxiliary || platform == null || recordType == null || (platform == "zhihu" && recordType == "question")

    JsonReader(StringReader(recordJson)).use { reader ->
        reader.isLenient = true
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "version" -> version = reader.nextInt()
                "platform" -> platform = reader.nextString()
                "recordType" -> recordType = reader.nextString()
                "sourceApp" -> sourceApp = if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull()
                    null
                } else {
                    reader.nextString()
                }
                "title" -> title = reader.nextString()
                "content" -> content = reader.nextString()
                "captureTime" -> captureTime = reader.nextLong()
                "authorId" -> if (needsAuxiliaryFields()) authorId = reader.nextString() else reader.skipValue()
                "authorName" -> if (needsAuxiliaryFields()) authorName = reader.nextString() else reader.skipValue()
                "sourceUrl" -> if (needsAuxiliaryFields()) sourceUrl = reader.nextString() else reader.skipValue()
                "extraMetadata" -> if (needsAuxiliaryFields() || recordJson.contains("record_role")) extraMetadata = reader.nextString() else reader.skipValue()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
    }

    require(version == 1) { "Unsupported record snapshot version" }
    val resolvedPlatform = requireNotNull(platform) { "Missing platform in snapshot" }
    val resolvedRecordType = requireNotNull(recordType) { "Missing recordType in snapshot" }
    val resolvedTitle = requireNotNull(title) { "Missing title in snapshot" }
    val resolvedContent = requireNotNull(content) { "Missing content in snapshot" }
    val resolvedCaptureTime = requireNotNull(captureTime) { "Missing captureTime in snapshot" }

    if (isAuxiliaryNoSnapshotFields(
            platform = resolvedPlatform,
            recordType = resolvedRecordType,
            sourceUrl = sourceUrl.orEmpty(),
            extraMetadata = extraMetadata ?: "{}",
            content = resolvedContent,
            authorId = authorId.orEmpty(),
            authorName = authorName.orEmpty()
        )
    ) {
        return null
    }

    return SnapshotStatsEntry(
        platform = resolvedPlatform,
        recordType = resolvedRecordType,
        sourceApp = sourceApp,
        captureTime = resolvedCaptureTime,
        primary = com.melonhu.indexrecord.presentation.RecordContentPolicy.isPrimaryContent(
            resolvedPlatform, resolvedRecordType, extraMetadata.orEmpty()
        ),
        wordCount = WordCountUtils.countWords(resolvedTitle, resolvedContent)
    )
}

/** Remains identical when an on-demand legacy backup replaces the live-index fallback. */
internal fun legacySnapshotKey(record: UniversalRecord): String = "legacy:${record.id}:${record.platform}:${record.platformId}"
