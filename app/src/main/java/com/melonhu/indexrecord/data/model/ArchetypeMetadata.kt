package com.melonhu.indexrecord.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.legacy.LegacyRecordCompat

internal data class CollectionInfoRow(
    val label: String,
    val value: String
)

/**
 * Platform-agnostic immutable metadata for the SUBJECT_COLLECTION archetype
 * (e.g., movies, books, games, music, courses, products).
 * Reads declarative `_std.subject` first and delegates to LegacyRecordCompat for historical rows.
 */
internal class CollectionDetailMetadata(
    val title: String = "",
    val originalTitle: String = "",
    val subtypeLabel: String = "条目",
    val year: String = "",
    val subtitle: String = "",
    val coverUrl: String = "",
    val accentColor: String = "",
    val intro: String = "",
    val ratingLabel: String = "评分",
    val ratingBadge: String = "",
    val ratingValue: Double = 0.0,
    val ratingStars: Double = 0.0,
    val ratingCount: Long = 0L,
    honors: List<String> = emptyList(),
    genres: List<String> = emptyList(),
    infoRows: List<CollectionInfoRow> = emptyList()
) {
    val honors: List<String> = immutableList(honors)
    val genres: List<String> = immutableList(genres)
    val infoRows: List<CollectionInfoRow> = immutableList(infoRows)
    val subjectTitle: String get() = title

    companion object {
        fun from(record: RecordContent): CollectionDetailMetadata {
            val root = runCatching { JsonParser.parseString(record.extraMetadata).asJsonObject }.getOrElse { JsonObject() }
            val stdSubject = root.getAsJsonObject("_std")?.getAsJsonObject("subject")
            if (stdSubject != null && stdSubject.size() > 0) {
                return fromStdJson(record, stdSubject)
            }
            return LegacyRecordCompat.resolveLegacyCollectionMetadata(record, root)
        }

        private fun fromStdJson(record: RecordContent, obj: JsonObject): CollectionDetailMetadata {
            fun str(key: String): String =
                obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            fun dbl(key: String): Double =
                obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull() ?: 0.0
            fun lng(key: String): Long =
                obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull() ?: 0L
            fun strList(key: String): List<String> =
                obj.getAsJsonArray(key)?.mapNotNull {
                    it.takeIf { p -> p.isJsonPrimitive }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() }
                }.orEmpty()
            val rows = obj.getAsJsonArray("infoRows")?.mapNotNull { item ->
                val o = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val l = o.get("label")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim()
                val v = o.get("value")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim()
                if (l.isBlank() || v.isBlank()) null else CollectionInfoRow(l, v)
            }.orEmpty()
            return CollectionDetailMetadata(
                title = str("title").ifBlank { record.title },
                originalTitle = str("originalTitle"),
                subtypeLabel = str("subtypeLabel").ifBlank { "条目" },
                year = str("year"),
                subtitle = str("subtitle"),
                coverUrl = str("coverUrl"),
                accentColor = str("accentColor"),
                intro = str("intro").ifBlank { record.content },
                ratingLabel = str("ratingLabel").ifBlank { "评分" },
                ratingBadge = str("ratingBadge"),
                ratingValue = dbl("ratingValue"),
                ratingStars = dbl("ratingStars"),
                ratingCount = lng("ratingCount"),
                honors = strList("honors"),
                genres = strList("genres"),
                infoRows = rows
            )
        }
    }
}

internal data class QaTopicRef(val id: String, val name: String)

internal data class QaAnswerRef(
    val id: String,
    val excerpt: String,
    val createdTimeSec: Long,
    val updatedTimeSec: Long,
    val voteupCount: Long,
    val commentCount: Long,
    val authorId: String,
    val authorName: String,
    val authorAvatar: String,
    val excerptFormat: RecordBodyFormat = RecordBodyFormat.HTML,
    val targetPlatformId: String = ""
)

internal class QaCollectionMetadata(
    val excerpt: String = "",
    topics: List<QaTopicRef> = emptyList(),
    answerRefs: List<QaAnswerRef> = emptyList()
) {
    val topics: List<QaTopicRef> = immutableList(topics)
    val answerRefs: List<QaAnswerRef> = immutableList(answerRefs)

    companion object {
        fun from(record: RecordContent): QaCollectionMetadata {
            val root = runCatching { JsonParser.parseString(record.extraMetadata).asJsonObject }.getOrElse { JsonObject() }
            val stdQa = root.getAsJsonObject("_std")?.getAsJsonObject("qa")
            if (stdQa != null && stdQa.size() > 0) {
                return fromStdJson(record, stdQa)
            }
            return LegacyRecordCompat.resolveLegacyQaMetadata(record, root)
        }

        private fun fromStdJson(record: RecordContent, obj: JsonObject): QaCollectionMetadata {
            fun JsonObject.str(k: String): String = get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            fun JsonObject.lng(k: String): Long = get(k)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull() ?: 0L
            val topics = obj.getAsJsonArray("topics")?.mapNotNull { item ->
                val o = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val id = o.str("id")
                val name = o.str("name")
                if (id.isBlank() || name.isBlank()) null else QaTopicRef(id, name)
            }.orEmpty()
            val refs = obj.getAsJsonArray("answerRefs")?.mapNotNull { item ->
                val o = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val id = o.str("id")
                val targetPid = o.str("targetPlatformId").ifBlank { id }
                if (id.isBlank() && targetPid.isBlank()) return@mapNotNull null
                val format = RecordBodyFormat.fromStorageOrNull(o.str("excerptFormat")) ?: RecordBodyFormat.HTML
                QaAnswerRef(
                    id = id.ifBlank { targetPid },
                    excerpt = o.str("excerpt"),
                    createdTimeSec = o.lng("createdTimeSec"),
                    updatedTimeSec = o.lng("updatedTimeSec"),
                    voteupCount = o.lng("voteupCount"),
                    commentCount = o.lng("commentCount"),
                    authorId = o.str("authorId"),
                    authorName = o.str("authorName").ifBlank { "匿名用户" },
                    authorAvatar = o.str("authorAvatar"),
                    excerptFormat = format,
                    targetPlatformId = targetPid
                )
            }.orEmpty().distinctBy { it.id }
            return QaCollectionMetadata(
                excerpt = obj.str("excerpt"),
                topics = topics,
                answerRefs = refs
            )
        }
    }
}

/**
 * Platform-agnostic metadata for the FORUM_THREAD archetype (floors + sub-replies).
 */
internal data class ForumRecordMetadata(
    val forumName: String = "",
    val forumSuffix: String = "",
    val threadTitle: String = "",
    val floorNumber: Long? = null,
    val subFloorNumber: Long? = null,
    val replyToName: String = "",
    val replyToId: String = "",
    val replyCount: Long? = null
) {
    val displayForumBadge: String
        get() = if (forumName.isBlank()) "" else "$forumName$forumSuffix"

    companion object {
        fun from(record: RecordContent): ForumRecordMetadata {
            val root = runCatching { JsonParser.parseString(record.extraMetadata).asJsonObject }.getOrElse { JsonObject() }
            val std = root.getAsJsonObject("_std")
            val legacy by lazy { LegacyRecordCompat.resolveLegacyForumMetadata(record, root) }
            if (std != null && (
                std.has("forum_name") || std.has("floor_number") || std.has("sub_floor_number") ||
                std.has("thread_title") || std.has("reply_to_name")
            )) {
                fun str(k: String): String = std.get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                fun lng(k: String): Long? = std.get(k)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
                return ForumRecordMetadata(
                    forumName = str("forum_name").ifBlank { legacy.forumName },
                    forumSuffix = str("forum_suffix").ifBlank { legacy.forumSuffix },
                    threadTitle = str("thread_title").ifBlank { legacy.threadTitle },
                    floorNumber = lng("floor_number") ?: legacy.floorNumber,
                    subFloorNumber = lng("sub_floor_number") ?: legacy.subFloorNumber,
                    replyToName = str("reply_to_name").ifBlank { legacy.replyToName },
                    replyToId = str("reply_to_id").ifBlank { legacy.replyToId },
                    replyCount = lng("reply_count") ?: legacy.replyCount
                )
            }
            return legacy
        }
    }
}
