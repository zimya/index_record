package com.melonhu.indexrecord.logic

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.UniversalRecord
import java.util.regex.Pattern

/** Pure persistence-layer merge and legacy record helpers decoupled from external parser plugins. */

data class RedditReadVisit(val postId: String, val token: String?, val captureTime: Long)

object ZhihuQuestionHelpers {
    private val PATTERN_ZHIHU_QUESTION_FEEDS = Pattern.compile(
        "(?:https?://(?:www\\.)?zhihu\\.com/api/v4/questions/(\\d+)/feeds/?)|(?:https?://api\\.zhihu\\.com/questions/(\\d+)/feeds/?)"
    )
    private val gson = Gson()

    fun isQuestionFeeds(cleanUrl: String): Boolean =
        PATTERN_ZHIHU_QUESTION_FEEDS.matcher(cleanUrl).matches()

    fun isAuxiliaryQuestion(record: UniversalRecord): Boolean = isAuxiliaryQuestion(
        platform = record.platform,
        recordType = record.recordType,
        sourceUrl = record.sourceUrl,
        extraMetadata = record.extraMetadata,
        content = record.content,
        authorId = record.authorId,
        authorName = record.authorName
    )

    internal fun isAuxiliaryQuestion(
        platform: String,
        recordType: String,
        sourceUrl: String,
        extraMetadata: String,
        content: String,
        authorId: String,
        authorName: String
    ): Boolean {
        if (platform != "zhihu" || recordType != "question") return false
        val cleanUrl = sourceUrl.substringBefore("?")
        if (isQuestionFeeds(cleanUrl)) return true
        val meta = runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrNull()
        if (meta?.has("is_auxiliary") == true || meta?.has("is_feed_response") == true) return true
        return content.isBlank() && authorId.isBlank() && authorName.isBlank() && meta?.has("answer_refs") == true
    }

    fun mergeQuestionExtra(existing: String, incoming: String): String {
        val oldObj = try { JsonParser.parseString(existing).asJsonObject } catch (_: Exception) { JsonObject() }
        val newObj = try { JsonParser.parseString(incoming).asJsonObject } catch (_: Exception) { JsonObject() }
        for ((key, value) in oldObj.entrySet()) {
            if (!newObj.has(key)) newObj.add(key, value)
        }
        if (oldObj.has("answer_refs") && newObj.has("answer_refs") &&
            oldObj.get("answer_refs").isJsonArray && newObj.get("answer_refs").isJsonArray
        ) {
            val merged = JsonArray()
            val seen = HashSet<String>()
            fun addAll(arr: JsonArray) {
                for (e in arr) {
                    if (!e.isJsonObject) continue
                    val id = e.asJsonObject.safeStr("id")
                    if (id.isBlank() || !seen.add(id)) continue
                    merged.add(e)
                }
            }
            addAll(newObj.getAsJsonArray("answer_refs"))
            addAll(oldObj.getAsJsonArray("answer_refs"))
            newObj.add("answer_refs", merged)
        }
        return gson.toJson(newObj)
    }

    fun extractAnswerIdsFromQuestionExtra(extra: String): List<String> {
        val obj = try { JsonParser.parseString(extra).asJsonObject } catch (_: Exception) { return emptyList() }
        val arr = obj.getAsJsonArray("answer_refs") ?: return emptyList()
        val ids = ArrayList<String>(arr.size())
        for (e in arr) {
            if (!e.isJsonObject) continue
            val id = e.asJsonObject.safeStr("id")
            if (id.isNotBlank()) ids.add(id)
        }
        return ids
    }
}

object DoubanMergeHelpers {
    fun sampleSubjectTitle(subjectId: String): String = when (subjectId) {
        "1292722" -> "泰坦尼克号"
        "1007305" -> "红楼梦"
        "35282427" -> "One Last Kiss"
        "26817171" -> "塞尔达传说 旷野之息"
        else -> ""
    }

    fun mergeSubjectExtra(existingExtra: String, newExtra: String): String {
        if (existingExtra.isBlank()) return newExtra
        if (newExtra.isBlank()) return existingExtra
        return try {
            val existObj = JsonParser.parseString(existingExtra).asJsonObject
            val newObj = JsonParser.parseString(newExtra).asJsonObject
            for ((k, v) in newObj.entrySet()) {
                val isMeaningful = when {
                    v.isJsonNull -> false
                    v.isJsonPrimitive -> {
                        val p = v.asJsonPrimitive
                        if (p.isString) p.asString.isNotBlank()
                        else if (p.isNumber) p.asDouble > 0
                        else true
                    }
                    v.isJsonArray -> v.asJsonArray.size() > 0
                    v.isJsonObject -> v.asJsonObject.size() > 0
                    else -> true
                }
                if (isMeaningful || !existObj.has(k)) existObj.add(k, v)
            }
            existObj.toString()
        } catch (_: Exception) {
            newExtra.ifBlank { existingExtra }
        }
    }
}

object XMergeHelpers {
    private val gson = Gson()

    fun mergeTweetExtra(existing: String, incoming: String): String {
        val oldObj = try { JsonParser.parseString(existing).asJsonObject } catch (_: Exception) { JsonObject() }
        val newObj = try { JsonParser.parseString(incoming).asJsonObject } catch (_: Exception) { JsonObject() }
        for ((key, value) in oldObj.entrySet()) {
            if (!newObj.has(key)) {
                newObj.add(key, value)
            } else if (key.endsWith("_count")) {
                val oldVal = oldObj.safeLng(key)
                val newVal = newObj.safeLng(key)
                if (oldVal > newVal) newObj.addProperty(key, oldVal)
            }
        }
        return gson.toJson(newObj)
    }
}

object ThreadsMergeHelpers {
    fun mergeRecord(existing: UniversalRecord, incoming: UniversalRecord) {
        if (existing.platform != "threads" || incoming.platform != "threads" || existing.platformId != incoming.platformId) return
        mergeMicroblogRecord(existing, incoming)
    }
}

object BlueskyMergeHelpers {
    fun mergeRecord(existing: UniversalRecord, incoming: UniversalRecord) {
        if (existing.platform != "bluesky" || incoming.platform != "bluesky" || existing.platformId != incoming.platformId) return
        mergeMicroblogRecord(existing, incoming)
    }
}

private fun mergeMicroblogRecord(existing: UniversalRecord, incoming: UniversalRecord) {
    if (incoming.parentId.isBlank()) incoming.parentId = existing.parentId
    if (incoming.parentId.isNotBlank() || existing.recordType == "comment") incoming.recordType = "comment"
    if (incoming.content.isBlank() || existing.content.length > incoming.content.length) {
        incoming.content = existing.content
        incoming.contentFormat = existing.contentFormat
    }
    if (incoming.authorId.isBlank()) incoming.authorId = existing.authorId
    if (incoming.authorName.isBlank()) incoming.authorName = existing.authorName
    if (incoming.authorAvatar.isBlank()) incoming.authorAvatar = existing.authorAvatar
    if (incoming.sourceUrl.isBlank()) incoming.sourceUrl = existing.sourceUrl
    incoming.publishTime = maxOf(existing.publishTime, incoming.publishTime)
    incoming.captureTime = maxOf(existing.captureTime, incoming.captureTime)
    val merged = runCatching { JsonParser.parseString(existing.extraMetadata).asJsonObject }.getOrElse { JsonObject() }
    val next = runCatching { JsonParser.parseString(incoming.extraMetadata).asJsonObject }.getOrElse { JsonObject() }
    next.entrySet().forEach { (key, value) ->
        val empty = value.isJsonNull ||
            (value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isBlank()) ||
            (value.isJsonArray && value.asJsonArray.size() == 0) ||
            (value.isJsonObject && value.asJsonObject.size() == 0)
        if (!empty) merged.add(key, value)
    }
    incoming.extraMetadata = merged.toString()
}

object RedditMergeHelpers {
    fun mergeRecord(existing: UniversalRecord, incoming: UniversalRecord) {
        if (existing.platform != "reddit" || incoming.platform != "reddit" || existing.platformId != incoming.platformId) return
        val old = runCatching { JsonParser.parseString(existing.extraMetadata).asJsonObject }.getOrElse { JsonObject() }
        val new = runCatching { JsonParser.parseString(incoming.extraMetadata).asJsonObject }.getOrElse { JsonObject() }
        val olderCapture = incoming.captureTime < existing.captureTime
        val oldRank = bodyRank(old, existing.content)
        val newRank = bodyRank(new, incoming.content)
        val keepText = newRank == 0 || oldRank > newRank || (oldRank == newRank && olderCapture) ||
            (oldRank == newRank && oldRank < 3 && text(existing, old).length > text(incoming, new).length)
        val selectedText = if (keepText) text(existing, old) else text(incoming, new)
        val bodyMeta = (if (keepText) old else new).deepCopy()
        val oldMedia = media(old)
        val newMedia = media(new)
        val keepMedia = newMedia.isEmpty() || (oldMedia.isNotEmpty() &&
            ((old["media_complete"]?.toString() == "true" && new["media_complete"]?.toString() != "true") || olderCapture))
        val selectedMedia = if (keepMedia) oldMedia else newMedia
        val mediaMeta = (if (keepMedia) old else new).deepCopy()

        for ((key, value) in new.entrySet()) {
            val empty = value.isJsonNull ||
                (value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isBlank()) ||
                (value.isJsonArray && value.asJsonArray.size() == 0) ||
                (value.isJsonObject && value.asJsonObject.size() == 0)
            if (!empty && (!olderCapture || !old.has(key))) old.add(key, value)
        }
        listOf("body_source", "body_complete", "body_length").forEach { key ->
            old.remove(key)
            bodyMeta[key]?.let { old.add(key, it) }
        }
        if (oldRank > 0 || newRank > 0) old.addProperty("body_length", selectedText.length)
        listOf("media_markdown", "media_complete").forEach { key ->
            old.remove(key)
            mediaMeta[key]?.let { old.add(key, it) }
        }
        incoming.content = combineBody(selectedText, selectedMedia)
        incoming.contentFormat = if (keepText) existing.contentFormat else incoming.contentFormat
        incoming.extraMetadata = old.toString()
        if (incoming.parentId.isBlank() || (olderCapture && existing.parentId.isNotBlank())) incoming.parentId = existing.parentId
        if (incoming.title.isBlank() || (olderCapture && existing.title.isNotBlank())) incoming.title = existing.title
        if (incoming.authorId.isBlank() || (olderCapture && existing.authorId.isNotBlank())) incoming.authorId = existing.authorId
        if (incoming.authorName.isBlank() || (olderCapture && existing.authorName.isNotBlank())) incoming.authorName = existing.authorName
        if (incoming.authorAvatar.isBlank() || (olderCapture && existing.authorAvatar.isNotBlank())) incoming.authorAvatar = existing.authorAvatar
        if (incoming.sourceUrl.isBlank() || (existing.sourceUrl.contains("/r/") && !incoming.sourceUrl.contains("/r/"))) incoming.sourceUrl = existing.sourceUrl
        if (incoming.publishTime == 0L) incoming.publishTime = existing.publishTime
        incoming.captureTime = maxOf(existing.captureTime, incoming.captureTime)
    }

    private fun combineBody(text: String, media: List<String>): String = when {
        media.isEmpty() -> text
        text.isEmpty() -> media.joinToString("\n\n")
        else -> text + "\n\n" + media.joinToString("\n\n")
    }

    private fun bodyRank(meta: JsonObject, content: String): Int = when (meta["body_source"]?.takeIf { it.isJsonPrimitive }?.asString) {
        "markdown" -> 3
        "html" -> 2
        "preview" -> 1
        else -> if (content.isNotBlank() && !meta.has("media_markdown")) 1 else 0
    }

    private fun text(record: UniversalRecord, meta: JsonObject): String {
        val length = meta["body_length"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
        return when {
            length != null && length in 0..record.content.length -> record.content.take(length)
            meta.has("media_markdown") && !meta.has("body_source") -> ""
            else -> record.content
        }
    }

    private fun media(meta: JsonObject): List<String> = meta["media_markdown"]?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isString }?.asString }
        ?.filter { it.isNotBlank() }.orEmpty()
}

object TiebaMergeHelpers {
    private const val MAX_BYTES = 16 * 1024 * 1024
    private val identityKeys = setOf("thread_id", "post_id", "floor_post_id", "forum_id", "reply_to_id", "floor")

    data class MergedContent(val content: String, val contentFormat: String)

    fun mergeRecordContent(existing: UniversalRecord, incoming: UniversalRecord): MergedContent {
        val selected = when {
            incoming.content.isBlank() -> existing
            existing.content.isBlank() -> incoming
            else -> {
                val oldQuality = parse(existing.extraMetadata)?.let(::quality) ?: 1
                val newQuality = parse(incoming.extraMetadata)?.let(::quality) ?: 1
                if (newQuality > oldQuality ||
                    newQuality == oldQuality && incoming.content.length > existing.content.length
                ) incoming else existing
            }
        }
        return MergedContent(selected.content, selected.contentFormat)
    }

    fun mergeExtra(existing: String, incoming: String): String {
        val old = parse(existing)
        val new = parse(incoming)
        if (old == null) return new?.toString() ?: "{}"
        if (new == null) return old.toString()
        return merge(old, new, quality(new) > quality(old)).toString()
    }

    private fun parse(value: String): JsonObject? = try {
        if (value.length > MAX_BYTES) null else JsonParser.parseString(value).asJsonObject
    } catch (_: Exception) { null }

    private fun quality(value: JsonObject): Int = when (value.safeStr("is_preview")) {
        "false" -> 2
        "true" -> 0
        else -> 1
    }

    private fun meaningful(value: JsonElement?): Boolean = when {
        value == null || value.isJsonNull -> false
        value.isJsonPrimitive -> if (value.asJsonPrimitive.isString) value.asString.isNotBlank() && value.asString != "0" else true
        value.isJsonArray -> value.asJsonArray.size() > 0
        value.isJsonObject -> value.asJsonObject.size() > 0
        else -> false
    }

    private fun merge(old: JsonObject, new: JsonObject, preferNew: Boolean): JsonObject {
        val result = old.deepCopy()
        for ((key, value) in new.entrySet()) {
            val previous = result.get(key)
            when {
                !meaningful(value) -> Unit
                !meaningful(previous) -> result.add(key, value.deepCopy())
                key == "is_preview" -> {
                    if (previous.isJsonPrimitive && value.isJsonPrimitive)
                        result.addProperty(key, previous.asString == "true" && value.asString == "true")
                }
                key.endsWith("_count") || key == "page" -> {
                    val a = previous.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
                    val b = value.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
                    if (a != null && b != null) result.addProperty(key, maxOf(a, b))
                }
                previous.isJsonObject && value.isJsonObject -> result.add(key, merge(previous.asJsonObject, value.asJsonObject, preferNew))
                previous.isJsonArray && value.isJsonArray -> {
                    if (key == "content_segments") {
                        if (bodySize(value.asJsonArray) > bodySize(previous.asJsonArray) && quality(new) >= quality(old)) {
                            result.add(key, value.deepCopy())
                        }
                    } else result.add(key, union(previous.asJsonArray, value.asJsonArray, preferNew))
                }
                previous.isJsonPrimitive && value.isJsonPrimitive -> {
                    val oldNumber = previous.asString.toLongOrNull()
                    val newNumber = value.asString.toLongOrNull()
                    if ((oldNumber == 0L && newNumber != null && newNumber > 0) ||
                        (preferNew && key !in identityKeys && newNumber != 0L)
                    ) result.add(key, value.deepCopy())
                }
            }
        }
        return result
    }

    private fun bodySize(parts: JsonArray): Int = parts.sumOf { part ->
        if (part.isJsonObject) part.asJsonObject.entrySet().sumOf { (key, value) ->
            if (key in setOf("text", "src", "origin_src", "originSrc", "link", "voice_md5") && value.isJsonPrimitive)
                value.asString.length else 0
        } else 0
    }

    private fun union(old: JsonArray, new: JsonArray, preferNew: Boolean): JsonArray {
        val values = linkedMapOf<String, JsonElement>()
        for (value in old + new) {
            val identity = if (value.isJsonObject) {
                val id = listOf("platformId", "platform_id", "post_id", "id")
                    .firstNotNullOfOrNull { k -> value.asJsonObject.safeStr(k).takeIf { it.isNotBlank() } }
                id?.let { "id:$it" } ?: value.toString()
            } else value.toString()
            val previous = values[identity]
            values[identity] = if (previous?.isJsonObject == true && value.isJsonObject)
                merge(previous.asJsonObject, value.asJsonObject, preferNew) else value.deepCopy()
        }
        return JsonArray().apply { values.values.forEach { add(it) } }
    }
}

private fun JsonObject.safeStr(key: String): String =
    if (has(key) && !get(key).isJsonNull) runCatching { get(key).asString }.getOrDefault("") else ""

private fun JsonObject.safeLng(key: String): Long =
    if (has(key) && !get(key).isJsonNull) runCatching { get(key).asLong }.getOrDefault(0L) else 0L
