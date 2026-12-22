package com.melonhu.indexrecord.data.model

import com.google.gson.JsonParser

/** Relation semantics, not a generic 'parent': each kind has its own navigation/missing policy. */
internal sealed interface RecordRelation {
    val target: RecordIdentity
    data class AnswerToQuestion(override val target: RecordIdentity) : RecordRelation
    data class ReplyTo(override val target: RecordIdentity) : RecordRelation
    data class BelongsToSubject(override val target: RecordIdentity) : RecordRelation
    data class FloorInThread(override val target: RecordIdentity) : RecordRelation
    data class ReferencesContent(override val target: RecordIdentity) : RecordRelation
}

/** Whether the relation target is captured locally, only described by a reference, or absent. */
internal enum class RelatedTargetState {
    RECORDED,
    REFERENCE_ONLY,
    MISSING
}

/** The storage boundary is the only place that interprets the overloaded parentId column. */
internal fun RecordContent.directRelation(): RecordRelation? {

    if (parentId.isBlank()) return null
    val target = RecordIdentity.of(platform, parentId)
    // Plugin-declared explicit relation kind in _std.relation_kind takes precedence when present.
    val stdKind = runCatching {
        JsonParser.parseString(extraMetadata).asJsonObject
            .getAsJsonObject("_std")
            ?.get("relation_kind")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.lowercase()
    }.getOrNull()
    when (stdKind) {
        "answer_to_question" -> return RecordRelation.AnswerToQuestion(target)
        "reply_to" -> return RecordRelation.ReplyTo(target)
        "belongs_to_subject" -> return RecordRelation.BelongsToSubject(target)
        "floor_in_thread" -> return RecordRelation.FloorInThread(target)
        "references_content" -> return RecordRelation.ReferencesContent(target)
    }
    return when {
        platform == "zhihu" && recordType == "answer" && parentId.startsWith("zhihu_question_") ->
            RecordRelation.AnswerToQuestion(target)
        platform == "coolapk" && recordType == "answer" && parentId.startsWith("coolapk_question_") ->
            RecordRelation.AnswerToQuestion(target)
        platform == "douban" && recordType != "comment" && parentId.startsWith("douban_") ->
            RecordRelation.BelongsToSubject(target)
        platform == "tieba" && recordType == "floor" -> RecordRelation.FloorInThread(target)
        platform == "bilibili" && recordType == "comment" -> BilibiliTopic.fromCommentId(platformId)
            ?.takeIf { parentId != platformId && (parentId == it.parentId || it.ownsCommentId(parentId)) }
            ?.let { RecordRelation.ReplyTo(target) }
        platform == "netease" && recordType == "comment" -> NeteaseThread.fromCommentId(platformId)
            ?.takeIf { parentId != platformId && (parentId == it.parentId || it.ownsCommentId(parentId)) }
            ?.let { RecordRelation.ReplyTo(target) }
        recordType == "comment" -> RecordRelation.ReplyTo(target)
        platform in setOf("weibo", "threads", "bluesky") -> RecordRelation.ReferencesContent(target)
        else -> null
    }
}

internal fun RecordContent.replyTarget(): RecordIdentity? =
    (directRelation() as? RecordRelation.ReplyTo)?.target
