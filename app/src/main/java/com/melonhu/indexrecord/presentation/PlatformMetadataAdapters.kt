package com.melonhu.indexrecord.presentation

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.TiebaMetadata

/** Decode once at the boundary; platform adapters only receive the captured object. */
internal fun parseMetadataObject(extraMetadata: String): JsonObject =
    runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrElse { JsonObject() }

internal class ZhihuRecordMetadata(values: JsonObject) {
    val questionTarget: RecordIdentity? = values.metadataText("question_id").trim()
        .takeIf { it.isNotBlank() }?.let { RecordIdentity.of("zhihu", "zhihu_question_$it") }
    val excerpt: String = values.metadataText("excerpt")
    val titleImage: String = values.metadataText("title_image")
    val authorHeadline: String = values.metadataText("author_headline")
    val ipInfo: String? = values.metadataText("ip_info").takeIf { it.isNotBlank() }
}

/** Record-level fields, not the subject page's full-record fallbacks or aggregate rating. */
internal class DoubanRecordMetadata(values: JsonObject) {
    val intro: String = values.metadataText("intro")
    val cardSubtitle: String = values.metadataText("card_subtitle")
    val titleImage: String = values.metadataText("title_image")
    val groupName: String = values.metadataText("group_name")
    val subjectId: String = values.metadataText("subject_id")
    val subjectType: String = values.metadataText("subject_type").trim()
    val subjectTarget: RecordIdentity? = subjectId.trim().takeIf { it.isNotBlank() }?.let {
        RecordIdentity.of("douban", if (subjectType.isBlank()) "douban_$it" else "douban_${subjectType}_$it")
    }
    val subjectTitle: String = values.metadataText("subject_title")
    val ipInfo: String? = values.metadataText("ip_info").takeIf { it.isNotBlank() }
    val starCount: Double = values.metadataDecimal("star_count")?.takeIf { it > 0 && it <= 5 }
        ?: values.metadataDecimal("rating_value")?.takeIf { it in 0.0..5.0 } ?: 0.0
}

internal class CoolapkRecordMetadata(values: JsonObject) {
    val deviceTitle: String = values.metadataText("device_title")
    val ttitle: String = values.metadataText("ttitle")
    val feedType: String = values.metadataText("feed_type")
    val messageCover: String = values.metadataText("message_cover")
    val ratingScore: Double? = values.metadataDecimal("rating_score")
}

internal class HupuRecordMetadata(values: JsonObject) {
    val forumName: String = values.metadataText("forum_name")
    val fid: String = values.metadataText("fid")
    val floor: String = values.metadataText("floor")
    val location: String = values.metadataText("location")
}

internal class XiaoheiheRecordMetadata(values: JsonObject) {
    val ipLocation: String = values.metadataText("ip_location")
    val floor: String = values.metadataText("floor")
    val linkId: String = values.metadataText("link_id")
    val batteryCount: Long? = values.optionalEngagementCount("battery_count")
}

internal class BilibiliRecordMetadata(values: JsonObject) {
    val cover: String = values.metadataText("cover")
    val durationSeconds: Long? = values.optionalEngagementCount("duration")
    val danmakuCount: Long? = values.optionalEngagementCount("danmaku")
    val coinCount: Long? = values.optionalEngagementCount("coin")
    val images: List<String> = values.get("images")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
}

internal class NeteaseRecordMetadata(values: JsonObject) {
    val cover: String = values.metadataText("cover")
    val albumName: String = values.metadataText("album_name")
    val radioName: String = values.metadataText("radio_name")
    val durationSeconds: Long? = values.optionalEngagementCount("duration")
    val ipLocation: String = values.metadataText("ip_location")
    val images: List<String> = values.get("images")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
}

internal data class StandardRefTarget(
    val recordType: String,
    val platformId: String,
    val title: String,
    val subtitle: String
)

internal class StandardPluginMetadata(values: JsonObject) {
    val score: Long? = values.optionalLong("score")
    val useScoreMetric: Boolean = values.get("use_score_metric")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
    val commentsHasNextPage: Boolean? = values.get("comments_has_next_page")
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
    val danmakuCount: Long? = values.optionalEngagementCount("danmaku_count")
    val coinCount: Long? = values.optionalEngagementCount("coin_count")
    val batteryCount: Long? = values.optionalEngagementCount("battery_count")
    val ipLocation: String? = values.metadataText("ip_location").takeIf { it.isNotBlank() }
    val coverUrl: String = values.metadataText("cover_url")
    val durationSeconds: Long? = values.optionalEngagementCount("duration_sec")
    val likeLabel: String? = values.metadataText("like_label").takeIf { it.isNotBlank() }
    val replyLabel: String? = values.metadataText("reply_label").takeIf { it.isNotBlank() }
    val rootId: String? = values.metadataText("root_id").takeIf { it.isNotBlank() }
    val authorHeadline: String? = values.metadataText("author_headline").takeIf { it.isNotBlank() }
    val starRating: Double? = values.metadataDecimal("star_rating")?.takeIf { it > 0.0 && it <= 5.0 }
    val contextLabel: String? = values.metadataText("context_label").takeIf { it.isNotBlank() }
    val previewText: String? = values.metadataText("preview_text").takeIf { it.isNotBlank() }
    val previewFormat: String? = values.metadataText("preview_format").takeIf { it.isNotBlank() }
    val threadTitle: String? = values.metadataText("thread_title").takeIf { it.isNotBlank() }
    val groupTitle: String? = values.metadataText("group_title").takeIf { it.isNotBlank() }
    val groupTypeLabel: String? = values.metadataText("group_type_label").takeIf { it.isNotBlank() }
    val images: List<String> = values.get("images")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
    val extraBadges: List<String> = values.get("extra_badges")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        .orEmpty()
    val refTarget: StandardRefTarget? = values.getAsJsonObject("ref_target")?.let { o ->
        val pid = o.metadataText("platformId")
        val title = o.metadataText("title")
        if (pid.isBlank() || title.isBlank()) null
        else StandardRefTarget(
            recordType = o.metadataText("recordType").ifBlank { "subject" },
            platformId = pid,
            title = title,
            subtitle = o.metadataText("subtitle")
        )
    }
}

/**
 * Unified metadata view: `_std` (`standard`) is the primary platform-agnostic contract.
 * Legacy platform adapters remain populated lazily for pre-decoupling historical DB rows.
 */
internal class PlatformMetadataAdapters(values: JsonObject, platform: String) {
    constructor(extraMetadata: String, platform: String) : this(parseMetadataObject(extraMetadata), platform)

    val hasValues: Boolean = values.size() > 0
    val standard: StandardPluginMetadata? = values.get("_std")?.takeIf { it.isJsonObject }?.asJsonObject?.let(::StandardPluginMetadata)
    val engagement: EngagementMetadata = platformEngagement(platform, values)
    val zhihu: ZhihuRecordMetadata? = if (platform == "zhihu") ZhihuRecordMetadata(values) else null
    val douban: DoubanRecordMetadata? = if (platform == "douban") DoubanRecordMetadata(values) else null
    val tieba: TiebaMetadata? = if (platform == "tieba") TiebaMetadata(values) else null
    val reddit: RedditMetadata? = if (platform == "reddit") RedditMetadata(values) else null
    val coolapk: CoolapkRecordMetadata? = if (platform == "coolapk") CoolapkRecordMetadata(values) else null
    val hupu: HupuRecordMetadata? = if (platform == "hupu") HupuRecordMetadata(values) else null
    val xiaoheihe: XiaoheiheRecordMetadata? = if (platform == "xiaoheihe") XiaoheiheRecordMetadata(values) else null
    val bilibili: BilibiliRecordMetadata? = if (platform == "bilibili") BilibiliRecordMetadata(values) else null
    val netease: NeteaseRecordMetadata? = if (platform == "netease") NeteaseRecordMetadata(values) else null
}

private fun JsonObject.metadataText(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()

private fun JsonObject.metadataDecimal(key: String): Double? {
    val value = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    if (!value.isNumber && !value.isString) return null
    return value.asString.toDoubleOrNull()?.takeIf { it.isFinite() }
}
