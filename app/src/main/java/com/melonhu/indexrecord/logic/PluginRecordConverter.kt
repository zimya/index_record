package com.melonhu.indexrecord.logic

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.plugin.PluginManifest
import com.melonhu.indexrecord.plugin.PluginRecordDto
import com.melonhu.indexrecord.plugin.StandardMetadataDto

/**
 * Validates and converts plugin-emitted PluginRecordDto objects into UniversalRecord entities,
 * enforcing platform/type ownership, ID namespace isolation, valid contentFormat, and `_std` metadata encoding.
 */
object PluginRecordConverter {
    private val gson = Gson()
    private val VALID_FORMATS = RecordBodyFormat.entries.mapTo(HashSet()) { it.storageValue }

    data class ConvertedRecord(
        val record: UniversalRecord,
        val upsertOnly: Boolean,
        val readVisitKey: String?
    )

    sealed interface ConversionResult {
        data class Ok(val converted: ConvertedRecord) : ConversionResult
        data class Invalid(val reason: String) : ConversionResult
    }

    fun convert(dto: PluginRecordDto, manifest: PluginManifest?): ConversionResult {
        val platform = dto.platform.trim()
        val recordType = dto.recordType.trim()
        val platformId = dto.platformId.trim()
        val contentFormat = dto.contentFormat.trim()

        if (platform.isEmpty()) return ConversionResult.Invalid("Empty platform")
        if (recordType.isEmpty()) return ConversionResult.Invalid("Empty recordType")
        if (platformId.isEmpty()) return ConversionResult.Invalid("Empty platformId")
        if (!platformId.startsWith("${platform}_")) {
            return ConversionResult.Invalid("platformId '$platformId' must start with '${platform}_'")
        }
        if (contentFormat !in VALID_FORMATS) {
            return ConversionResult.Invalid("Unsupported contentFormat '$contentFormat'")
        }

        if (manifest != null) {
            val platformDesc = manifest.platforms.firstOrNull { it.platformId == platform }
                ?: return ConversionResult.Invalid("Plugin '${manifest.pluginId}' does not own platform '$platform'")
            if (platformDesc.recordTypes.none { it.type == recordType }) {
                return ConversionResult.Invalid("Platform '$platform' does not declare recordType '$recordType'")
            }
        }

        val extraJson = buildExtraMetadataJson(dto)
        val record = UniversalRecord(
            platform = platform,
            recordType = recordType,
            sourceApp = dto.sourceApp?.takeIf { it.isNotBlank() },
            platformId = platformId,
            title = dto.title,
            content = dto.content,
            authorId = dto.authorId,
            authorName = dto.authorName,
            authorAvatar = dto.authorAvatar,
            sourceUrl = dto.sourceUrl,
            parentId = dto.parentId,
            publishTime = dto.publishTime,
            captureTime = if (dto.captureTime > 0L) dto.captureTime else System.currentTimeMillis(),
            extraMetadata = extraJson,
            contentFormat = contentFormat
        )
        return ConversionResult.Ok(
            ConvertedRecord(
                record = record,
                upsertOnly = dto.upsertOnly,
                readVisitKey = dto.readVisitKey?.takeIf { it.isNotBlank() }
            )
        )
    }

    internal fun buildExtraMetadataJson(dto: PluginRecordDto): String {
        val base = dto.extraMetadataJson?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        } ?: JsonObject()

        val std = base.getAsJsonObject("_std") ?: JsonObject()
        var hasStd = std.size() > 0

        dto.canonicalId?.takeIf { it.isNotBlank() && it != dto.platformId }?.let {
            std.addProperty("canonical_id", it)
            hasStd = true
        }
        dto.rootId.takeIf { it.isNotBlank() }?.let {
            std.addProperty("root_id", it)
            hasStd = true
        }
        dto.relationKind.takeIf { it.isNotBlank() && !it.equals("NONE", ignoreCase = true) }?.let {
            std.addProperty("relation_kind", it.lowercase())
            hasStd = true
        }

        dto.stdMetadata?.let { m ->
            writeStdMetadata(std, m)
            if (std.size() > 0) hasStd = true
        }

        if (hasStd) {
            base.add("_std", std)
        }
        return gson.toJson(base)
    }

    private fun writeStdMetadata(target: JsonObject, m: StandardMetadataDto) {
        m.likeCount?.let { target.addProperty("like_count", it) }
        m.dislikeCount?.let { target.addProperty("dislike_count", it) }
        m.replyCount?.let { target.addProperty("reply_count", it) }
        m.repostCount?.let { target.addProperty("repost_count", it) }
        m.quoteCount?.let { target.addProperty("quote_count", it) }
        m.shareCount?.let { target.addProperty("share_count", it) }
        m.bookmarkCount?.let { target.addProperty("bookmark_count", it) }
        m.favoriteCount?.let { target.addProperty("favorite_count", it) }
        m.viewCount?.let { target.addProperty("view_count", it) }
        m.score?.let { target.addProperty("score", it) }
        m.ipLocation?.takeIf { it.isNotBlank() }?.let { target.addProperty("ip_location", it) }
        m.coverUrl?.takeIf { it.isNotBlank() }?.let { target.addProperty("cover_url", it) }
        m.durationSec?.let { target.addProperty("duration_sec", it) }
        m.likeLabel?.takeIf { it.isNotBlank() }?.let { target.addProperty("like_label", it) }
        m.replyLabel?.takeIf { it.isNotBlank() }?.let { target.addProperty("reply_label", it) }
        m.images?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }?.let { imgs ->
            target.add("images", JsonArray().apply { imgs.forEach(::add) })
        }
        m.extraBadges?.filter { it.isNotBlank() }?.take(2)?.takeIf { it.isNotEmpty() }?.let { badges ->
            target.add("extra_badges", JsonArray().apply { badges.forEach(::add) })
        }
    }
}
