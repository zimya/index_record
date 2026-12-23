package com.melonhu.indexrecord.data.model

import com.google.gson.JsonParser
import com.melonhu.indexrecord.legacy.LegacyRecordCompat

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

/** The storage boundary interprets relationKind first, then `_std.relation_kind`, then legacy rules. */
internal fun RecordContent.directRelation(): RecordRelation? {
    if (parentId.isBlank()) return null
    val target = RecordIdentity.of(platform, parentId)

    val declaredKind = relationKind?.trim()?.lowercase()?.takeIf { it.isNotBlank() && it != "none" }
        ?: runCatching {
            if (!extraMetadata.contains("\"_std\"")) null
            else JsonParser.parseString(extraMetadata).asJsonObject
                .getAsJsonObject("_std")
                ?.get("relation_kind")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.trim()
                ?.lowercase()
        }.getOrNull()

    when (declaredKind) {
        "answer_to_question" -> return RecordRelation.AnswerToQuestion(target)
        "reply_to" -> return RecordRelation.ReplyTo(target)
        "belongs_to_subject" -> return RecordRelation.BelongsToSubject(target)
        "floor_in_thread" -> return RecordRelation.FloorInThread(target)
        "references_content" -> return RecordRelation.ReferencesContent(target)
    }
    return LegacyRecordCompat.inferLegacyRelation(this, target)
}

internal fun RecordContent.replyTarget(): RecordIdentity? =
    (directRelation() as? RecordRelation.ReplyTo)?.target
