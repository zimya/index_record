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

    @Suppress("USELESS_ELVIS")
    fun convert(dto: PluginRecordDto, manifest: PluginManifest?): ConversionResult {
        val platform = (dto.platform ?: "").trim()
        val recordType = (dto.recordType ?: "").trim()
        val platformId = (dto.platformId ?: "").trim()
        val contentFormat = (dto.contentFormat ?: "").trim()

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

        val declaredRole = manifest?.platforms
            ?.firstOrNull { it.platformId == platform }
            ?.recordTypes
            ?.firstOrNull { it.type == recordType }
            ?.resolvedRole
        val extraJson = buildExtraMetadataJson(dto, declaredRole)
        val normalizedCanonicalId = dto.canonicalId?.trim()?.takeIf { it.isNotBlank() }
        val normalizedRootId = (dto.rootId ?: "").trim().takeIf { it.isNotBlank() }
        val normalizedRelationKind = (dto.relationKind ?: "").trim()
            .takeIf { it.isNotBlank() && !it.equals("NONE", ignoreCase = true) }
            ?.lowercase()
        val record = UniversalRecord(
            platform = platform,
            recordType = recordType,
            sourceApp = dto.sourceApp?.takeIf { it.isNotBlank() },
            platformId = platformId,
            title = dto.title ?: "",
            content = dto.content ?: "",
            authorId = dto.authorId ?: "",
            authorName = dto.authorName ?: "",
            authorAvatar = dto.authorAvatar ?: "",
            sourceUrl = dto.sourceUrl ?: "",
            parentId = dto.parentId ?: "",
            publishTime = dto.publishTime,
            captureTime = if (dto.captureTime > 0L) dto.captureTime else System.currentTimeMillis(),
            extraMetadata = extraJson,
            contentFormat = contentFormat,
            canonicalId = normalizedCanonicalId,
            rootId = normalizedRootId,
            relationKind = normalizedRelationKind
        )
        return ConversionResult.Ok(
            ConvertedRecord(
                record = record,
                upsertOnly = dto.upsertOnly,
                readVisitKey = dto.readVisitKey?.takeIf { it.isNotBlank() }
            )
        )
    }

    @Suppress("USELESS_ELVIS")
    internal fun buildExtraMetadataJson(
        dto: PluginRecordDto,
        declaredRole: com.melonhu.indexrecord.plugin.RecordRole? = null
    ): String {
        val base = dto.extraMetadataJson?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        } ?: JsonObject()

        val std = base.getAsJsonObject("_std") ?: JsonObject()
        var hasStd = std.size() > 0

        if (declaredRole != null) {
            std.addProperty("record_role", declaredRole.name)
            hasStd = true
        }

        dto.canonicalId?.takeIf { it.isNotBlank() && it != dto.platformId }?.let {
            std.addProperty("canonical_id", it)
            hasStd = true
        }
        (dto.rootId ?: "").takeIf { it.isNotBlank() }?.let {
            std.addProperty("root_id", it)
            hasStd = true
        }
        (dto.relationKind ?: "").takeIf { it.isNotBlank() && !it.equals("NONE", ignoreCase = true) }?.let {
            std.addProperty("relation_kind", it.lowercase())
            hasStd = true
        }
        (dto.mergePolicy ?: "").takeIf { it.isNotBlank() && !it.equals("DEFAULT", ignoreCase = true) }?.let {
            std.addProperty("merge_policy", it.uppercase())
            hasStd = true
        }
        dto.bodyComplete?.let {
            std.addProperty("body_complete", it)
            hasStd = true
        }
        (dto.visitMode ?: "").takeIf { it.isNotBlank() && !it.equals("IMMEDIATE", ignoreCase = true) }?.let {
            std.addProperty("visit_mode", it.uppercase())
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
        m.commentLikeCount?.let { target.addProperty("comment_like_count", it) }
        m.dislikeCount?.let { target.addProperty("dislike_count", it) }
        m.replyCount?.let { target.addProperty("reply_count", it) }
        m.commentReplyCount?.let { target.addProperty("comment_reply_count", it) }
        m.repostCount?.let { target.addProperty("repost_count", it) }
        m.quoteCount?.let { target.addProperty("quote_count", it) }
        m.shareCount?.let { target.addProperty("share_count", it) }
        m.bookmarkCount?.let { target.addProperty("bookmark_count", it) }
        m.favoriteCount?.let { target.addProperty("favorite_count", it) }
        m.viewCount?.let { target.addProperty("view_count", it) }
        m.danmakuCount?.let { target.addProperty("danmaku_count", it) }
        m.coinCount?.let { target.addProperty("coin_count", it) }
        m.batteryCount?.let { target.addProperty("battery_count", it) }
        m.score?.let { target.addProperty("score", it) }
        m.useScoreMetric?.let { target.addProperty("use_score_metric", it) }
        m.commentsHasNextPage?.let { target.addProperty("comments_has_next_page", it) }
        m.ipLocation?.takeIf { it.isNotBlank() }?.let { target.addProperty("ip_location", it) }
        m.coverUrl?.takeIf { it.isNotBlank() }?.let { target.addProperty("cover_url", it) }
        m.durationSec?.let { target.addProperty("duration_sec", it) }
        m.likeLabel?.takeIf { it.isNotBlank() }?.let { target.addProperty("like_label", it) }
        m.replyLabel?.takeIf { it.isNotBlank() }?.let { target.addProperty("reply_label", it) }
        m.authorHeadline?.takeIf { it.isNotBlank() }?.let { target.addProperty("author_headline", it) }
        m.starRating?.takeIf { it > 0.0 }?.let { target.addProperty("star_rating", it) }
        m.contextLabel?.takeIf { it.isNotBlank() }?.let { target.addProperty("context_label", it) }
        m.previewText?.takeIf { it.isNotBlank() }?.let { target.addProperty("preview_text", it) }
        m.previewFormat?.takeIf { it.isNotBlank() }?.let { target.addProperty("preview_format", it) }
        m.forumName?.takeIf { it.isNotBlank() }?.let { target.addProperty("forum_name", it) }
        m.forumSuffix?.takeIf { it.isNotBlank() }?.let { target.addProperty("forum_suffix", it) }
        m.floorNumber?.let { target.addProperty("floor_number", it) }
        m.subFloorNumber?.let { target.addProperty("sub_floor_number", it) }
        m.threadTitle?.takeIf { it.isNotBlank() }?.let { target.addProperty("thread_title", it) }
        m.replyToName?.takeIf { it.isNotBlank() }?.let { target.addProperty("reply_to_name", it) }
        m.replyToId?.takeIf { it.isNotBlank() }?.let { target.addProperty("reply_to_id", it) }
        m.groupTitle?.takeIf { it.isNotBlank() }?.let { target.addProperty("group_title", it) }
        m.groupTypeLabel?.takeIf { it.isNotBlank() }?.let { target.addProperty("group_type_label", it) }
        m.images?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }?.let { imgs ->
            target.add("images", JsonArray().apply { imgs.forEach(::add) })
        }
        m.extraBadges?.filter { it.isNotBlank() }?.take(4)?.takeIf { it.isNotEmpty() }?.let { badges ->
            target.add("extra_badges", JsonArray().apply { badges.forEach(::add) })
        }
        m.subject?.let { target.add("subject", gson.toJsonTree(it)) }
        m.qa?.let { target.add("qa", gson.toJsonTree(it)) }
        m.refTarget?.let { target.add("ref_target", gson.toJsonTree(it)) }
    }
}
