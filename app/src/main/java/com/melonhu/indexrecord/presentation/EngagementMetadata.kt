package com.melonhu.indexrecord.presentation

import com.google.gson.JsonObject
import com.melonhu.indexrecord.legacy.LegacyRecordCompat

/** Missing, fractional, overflowing and malformed values are not captured counts. */
internal fun JsonObject.optionalLong(key: String): Long? {
    val value = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    if (!value.isNumber && !value.isString) return null
    return value.asString.toLongOrNull()
}

internal fun JsonObject.signedScore(): Long? = optionalLong("score")

internal fun JsonObject.optionalEngagementCount(key: String): Long? =
    optionalLong(key)?.takeIf { it >= 0L }

internal data class EngagementMetadata(
    val likeCount: Long? = null,
    val commentLikeCount: Long? = likeCount,
    val replyCount: Long? = null,
    val commentReplyCount: Long? = replyCount,
    val repostCount: Long? = null,
    val bookmarkCount: Long? = null,
    val viewCount: Long? = null,
    val quoteCount: Long? = null,
    val shareCount: Long? = null,
    val dislikeCount: Long? = null,
    val favoriteCount: Long? = null
)

/**
 * Prefers declarative `_std` engagement counts for ALL platforms; falls back to
 * LegacyRecordCompat only for pre-decoupling historical rows lacking `_std`.
 */
internal fun platformEngagement(platform: String, values: JsonObject): EngagementMetadata {
    val std = values.get("_std")?.takeIf { it.isJsonObject }?.asJsonObject
    if (std != null && hasAnyStdEngagement(std)) {
        val like = std.optionalEngagementCount("like_count")
        val reply = std.optionalEngagementCount("reply_count")
        return EngagementMetadata(
            likeCount = like,
            commentLikeCount = std.optionalEngagementCount("comment_like_count") ?: like,
            dislikeCount = std.optionalEngagementCount("dislike_count"),
            replyCount = reply,
            commentReplyCount = std.optionalEngagementCount("comment_reply_count") ?: reply,
            repostCount = std.optionalEngagementCount("repost_count"),
            quoteCount = std.optionalEngagementCount("quote_count"),
            shareCount = std.optionalEngagementCount("share_count"),
            bookmarkCount = std.optionalEngagementCount("bookmark_count"),
            favoriteCount = std.optionalEngagementCount("favorite_count"),
            viewCount = std.optionalEngagementCount("view_count")
        )
    }
    return LegacyRecordCompat.inferLegacyEngagement(platform, values)
}

private fun hasAnyStdEngagement(std: JsonObject): Boolean =
    std.has("like_count") || std.has("comment_like_count") || std.has("dislike_count") ||
        std.has("reply_count") || std.has("comment_reply_count") || std.has("repost_count") ||
        std.has("quote_count") || std.has("share_count") || std.has("bookmark_count") ||
        std.has("favorite_count") || std.has("view_count") || std.has("score")
