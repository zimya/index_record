package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.QaAnswerRef
import com.melonhu.indexrecord.data.model.QaCollectionMetadata
import com.melonhu.indexrecord.data.model.QaTopicRef
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.immutableMap
import io.objectbox.BoxStore
import kotlinx.coroutines.flow.Flow

internal enum class AnswerSort { LATEST, VOTEUP }

internal typealias ZhihuAnswerRef = QaAnswerRef
internal typealias ZhihuTopicRef = QaTopicRef

internal class QuestionDetailSnapshot(
    val record: DetailRecord,
    val excerpt: String = "",
    topics: List<QaTopicRef> = emptyList(),
    answerRefs: List<QaAnswerRef> = emptyList(),
    existingAnswers: Map<String, DetailRecord> = emptyMap()
) {
    val topics: List<QaTopicRef> = immutableList(topics)
    val answerRefs: List<QaAnswerRef> = immutableList(answerRefs)
    val existingAnswers: Map<String, DetailRecord> = immutableMap(existingAnswers)
}

internal class QuestionDetailRepository(private val store: BoxStore = ObjectBox.store) {
    private val graph = RecordGraphRepository(store)
    fun observe(seed: DetailRecord): Flow<Result<QuestionDetailSnapshot>> =
        graph.observeQaDetail(seed)
}

internal fun assembleQuestionDetailSnapshot(
    seed: DetailRecord,
    find: (RecordIdentity) -> DetailRecord?
): QuestionDetailSnapshot {
    val identity = RecordIdentity.of(seed.platform, seed.platformId, seed.canonicalId)
    val current = find(identity) ?: seed
    val qa = QaCollectionMetadata.from(current)
    val answers = qa.answerRefs.mapNotNull { ref ->
        val targetId = ref.targetPlatformId.ifBlank { ref.id }
        val answer = find(RecordIdentity.of(current.platform, targetId)) ?: return@mapNotNull null
        val relation = answer.directRelation()
        // A reference without parentId remains navigable; an explicit different question is excluded.
        if (relation is RecordRelation.AnswerToQuestion &&
            relation.target != identity &&
            relation.target.contentId != current.platformId
        ) return@mapNotNull null
        ref.id to answer
    }.toMap()
    return QuestionDetailSnapshot(current, qa.excerpt, qa.topics, qa.answerRefs, answers)
}
