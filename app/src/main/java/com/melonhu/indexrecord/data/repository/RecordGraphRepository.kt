package com.melonhu.indexrecord.data.repository

import com.google.gson.JsonParser
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.ForumRecordMetadata
import com.melonhu.indexrecord.data.model.QaCollectionMetadata
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.bilibiliTopic
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.data.model.distinctRecordIdentities
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.inCaptureRole
import com.melonhu.indexrecord.data.model.neteaseThread
import com.melonhu.indexrecord.data.model.refreshCaptureRoles
import com.melonhu.indexrecord.data.model.replyTarget
import com.melonhu.indexrecord.data.model.resolveRecordIdentity
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.data.model.toEntity
import com.melonhu.indexrecord.legacy.LegacyRecordCompat
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.flow.Flow

/**
 * Unified platform-agnostic graph query repository backing all 4 detail archetypes:
 * - STANDARD (single record + comment tree + related parent/root)
 * - SUBJECT_COLLECTION (collection subject + BelongsToSubject children)
 * - QA_QUESTION (question + answer refs resolved to stored answers)
 * - FORUM_THREAD (thread root + ordered floors + ordered sub-replies)
 *
 * Uses explicit `canonicalId`, `rootId`, and `relationKind` indices when present, and
 * falls back seamlessly to LegacyRecordCompat for pre-decoupling historical ObjectBox rows.
 */
internal class RecordGraphRepository(private val store: BoxStore = ObjectBox.store) {

    fun observeStandardDetail(seed: UniversalRecord): Flow<Result<RecordDetailSnapshot>> {
        val copy = seed.copy()
        return observeRecordSnapshots(store) {
            val queries = GraphQueries(store.boxFor(UniversalRecord::class.java), copy.platform)
            assembleRecordDetailSnapshot(copy, queries::findByIdentity, queries::comments)
        }
    }

    fun observeCollectionDetail(record: UniversalRecord): Flow<Result<DoubanSubjectSnapshot>> {
        val fallback = record.copy()
        return observeRecordSnapshots(store) {
            val box = store.boxFor(UniversalRecord::class.java)
            val platform = fallback.platform
            assembleCollectionSnapshot(
                record = fallback,
                findSubject = { id ->
                    val q = box.query()
                        .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                        .equal(UniversalRecord_.platformId, id, StringOrder.CASE_SENSITIVE)
                        .build()
                    try { q.findFirst() } finally { q.close() }
                },
                findRelated = { id ->
                    val q = box.query()
                        .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                        .equal(UniversalRecord_.parentId, id, StringOrder.CASE_SENSITIVE)
                        .orderDesc(UniversalRecord_.publishTime)
                        .build()
                    try { q.find() } finally { q.close() }
                }
            )
        }
    }

    fun observeQaDetail(seed: DetailRecord): Flow<Result<QuestionDetailSnapshot>> =
        observeRecordSnapshots(store) {
            val queries = GraphQueries(store.boxFor(UniversalRecord::class.java), seed.platform)
            assembleQuestionDetailSnapshot(seed) { identity ->
                queries.findByIdentity(identity)?.toDetailRecord()
            }
        }

    fun observeForumThread(record: DetailRecord): Flow<Result<TiebaDetailSnapshot>> {
        val entity = record.toEntity()
        return observeRecordSnapshots(store) {
            val box = store.boxFor(UniversalRecord::class.java)
            val platform = entity.platform
            assembleForumThreadSnapshot(
                record = entity,
                find = { id ->
                    if (id.isBlank()) null else {
                        val q = box.query()
                            .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                            .equal(UniversalRecord_.platformId, id, StringOrder.CASE_SENSITIVE)
                            .build()
                        try { q.findFirst() } finally { q.close() }
                    }
                },
                children = { ids ->
                    if (ids.isEmpty()) emptyList() else {
                        val q = box.query()
                            .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                            .`in`(UniversalRecord_.parentId, ids.distinct().toTypedArray(), StringOrder.CASE_SENSITIVE)
                            .build()
                        try { q.find() } finally { q.close() }
                    }
                }
            )
        }
    }

    private class GraphQueries(private val box: Box<UniversalRecord>, private val platform: String) {
        fun findByIdentity(identity: RecordIdentity): UniversalRecord? {
            val storageIds = identity.storageIds().toTypedArray()
            val byStorage = box.query()
                .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .`in`(UniversalRecord_.platformId, storageIds, StringOrder.CASE_SENSITIVE)
                .build()
            val matches = try { byStorage.find() } finally { byStorage.close() }
            val byCanonical = box.query()
                .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.canonicalId, identity.contentId, StringOrder.CASE_SENSITIVE)
                .build()
            return try { resolveRecordIdentity((matches + byCanonical.find()).distinctBy { it.id }) } finally { byCanonical.close() }
        }

        fun comments(record: UniversalRecord): List<UniversalRecord> {
            // Fast path 1: indexed rootId lookup (works for ALL platforms that emit rootId!)
            // IMPORTANT: Never short-circuit away legacy rows (rootId == null) when mixed with
            // new plugin rows (rootId != null); merge and deduplicate by identity.
            // A legacy parent without rootId may bridge two indexed descendants.
            if (platform == "reddit" && record.recordType == "comment") return bfsComments(record)
            val indexedByRoot = queryCommentsByRootId(record).orEmpty()

            val fallback: List<UniversalRecord> = when (platform) {
                "bilibili" -> {
                    val topic = record.bilibiliTopic()
                    if (topic != null) {
                        val q = box.query()
                            .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                            .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                            .startsWith(UniversalRecord_.platformId, topic.commentPrefix, StringOrder.CASE_SENSITIVE)
                            .build()
                        try { selectBilibiliComments(record, topic, q.find()) } finally { q.close() }
                    } else {
                        bfsComments(record)
                    }
                }
                "netease" -> {
                    val thread = record.neteaseThread()
                    if (thread != null) {
                        val q = box.query()
                            .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                            .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                            .startsWith(UniversalRecord_.platformId, thread.commentPrefix, StringOrder.CASE_SENSITIVE)
                            .build()
                        try { selectNeteaseComments(record, thread, q.find()) } finally { q.close() }
                    } else {
                        bfsComments(record)
                    }
                }
                "reddit" -> {
                    // Only scan legacy Reddit comments lacking rootId so new indexed comments
                    // do not force full-table scans while still preserving historical comments.
                    val q = box.query()
                        .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                        .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                        .isNull(UniversalRecord_.rootId)
                        .build()
                    val legacy = try { q.find() } finally { q.close() }
                    if (legacy.isEmpty()) emptyList()
                    else selectRedditComments(record, legacy + indexedByRoot)
                }
                else -> bfsComments(record)
            }

            if (indexedByRoot.isEmpty()) return fallback
            if (fallback.isEmpty()) return indexedByRoot
            return distinctRecordIdentities(indexedByRoot + fallback)
        }

        private fun bfsComments(record: UniversalRecord): List<UniversalRecord> =
            collectRecordComments(record) { parents ->
                val ids = parents.flatMap { it.storageIds() }.distinct().toTypedArray()
                val q = box.query()
                    .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                    .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                    .`in`(UniversalRecord_.parentId, ids, StringOrder.CASE_SENSITIVE)
                    .build()
                val members = try { q.find() } finally { q.close() }
                if (members.isEmpty()) return@collectRecordComments members
                val hasMultiRole = members.any { it.identity.storageIds().size > 1 || !it.canonicalId.isNullOrBlank() }
                if (!hasMultiRole) members else {
                    val roleIds = members.flatMap { it.identity.storageIds() }.distinct().toTypedArray()
                    val roles = box.query()
                        .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                        .`in`(UniversalRecord_.platformId, roleIds, StringOrder.CASE_SENSITIVE)
                        .build()
                    try { refreshCaptureRoles(members, roles.find()) } finally { roles.close() }
                }
            }

        private fun queryCommentsByRootId(record: UniversalRecord): List<UniversalRecord>? {
            val targetRoot = if (record.recordType == "comment") {
                record.rootId?.takeIf { it.isNotBlank() } ?: return null
            } else {
                record.platformId
            }
            val q = box.query()
                .equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.rootId, targetRoot, StringOrder.CASE_SENSITIVE)
                .build()
            val found = try { q.find() } finally { q.close() }
            if (found.isEmpty()) return null
            return if (record.recordType != "comment") {
                // Keep all comments belonging to this root post (including disconnected branches)
                distinctRecordIdentities(found.filter { it.identity != record.identity })
            } else {
                val byParent = found.groupBy { it.replyTarget() }
                collectRecordComments(record) { parents -> parents.flatMap { byParent[it].orEmpty() } }
            }
        }
    }
}

internal fun resolveDeclaredRootId(record: RecordContent): String? {
    record.rootId?.takeIf { it.isNotBlank() }?.let { return it }
    val stdRoot = runCatching {
        if (!record.extraMetadata.contains("\"_std\"")) null
        else JsonParser.parseString(record.extraMetadata).asJsonObject
            .getAsJsonObject("_std")
            ?.get("root_id")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()
    return stdRoot ?: LegacyRecordCompat.inferLegacyRootId(record)
}

internal fun assembleCollectionSnapshot(
    record: UniversalRecord,
    findSubject: (String) -> UniversalRecord?,
    findRelated: (String) -> List<UniversalRecord>
): DoubanSubjectSnapshot {
    val platform = record.platform
    val subject = findSubject(record.platformId)?.takeIf {
        it.platform == platform && it.recordType == record.recordType && it.platformId == record.platformId
    } ?: record
    val targetIdentity = RecordIdentity.of(platform, record.platformId, subject.canonicalId)
    val related = findRelated(record.platformId).filter {
        val relation = it.directRelation()
        relation is RecordRelation.BelongsToSubject &&
            (relation.target == targetIdentity || relation.target.contentId == record.platformId)
    }.map { it.toDetailRecord() }
    return DoubanSubjectSnapshot(subject.toDetailRecord(), related)
}

internal fun assembleForumThreadSnapshot(
    record: UniversalRecord,
    find: (String) -> UniversalRecord?,
    children: (List<String>) -> List<UniversalRecord>
): TiebaDetailSnapshot {
    fun findCopy(id: String): UniversalRecord? = find(id)?.copy()
    fun childCopies(ids: List<String>): List<UniversalRecord> = children(ids).map { it.copy() }
    fun UniversalRecord.relationIds(): Set<String> = when (val relation = directRelation()) {
        is RecordRelation.FloorInThread, is RecordRelation.ReplyTo -> relation.target.storageIds()
        else -> emptySet()
    }
    fun isThreadRoot(r: UniversalRecord): Boolean = r.recordType in setOf("lou", "post", "thread")

    val current = findCopy(record.platformId) ?: record.copy()
    val relation = current.directRelation()
    val targetIds = current.relationIds()
    val parent = if (relation is RecordRelation.ReplyTo) {
        targetIds.firstNotNullOfOrNull { findCopy(it) }
    } else null
    val parentThreadIds = (parent?.directRelation() as? RecordRelation.FloorInThread)?.target?.storageIds().orEmpty()
    val threadId = when {
        isThreadRoot(current) -> current.platformId
        relation is RecordRelation.FloorInThread -> targetIds.firstOrNull().orEmpty()
        !current.rootId.isNullOrBlank() -> current.rootId!!
        parent != null && isThreadRoot(parent) -> parent.platformId
        parentThreadIds.isNotEmpty() -> parentThreadIds.first()
        else -> resolveDeclaredRootId(current).orEmpty()
    }
    val thread = if (isThreadRoot(current)) current else findCopy(threadId)?.takeIf(::isThreadRoot)
    val floor = when {
        isThreadRoot(current) || current.recordType == "floor" -> current
        else -> parent?.takeIf { it.recordType == "floor" || isThreadRoot(it) }
    }
    val roots = if (isThreadRoot(current)) childCopies(listOf(current.platformId)) else emptyList()
    val floors = roots.filter { it.recordType == "floor" }
        .sortedWith(compareBy<UniversalRecord> {
            ForumRecordMetadata.from(it).floorNumber?.takeIf { n -> n > 0 } ?: Long.MAX_VALUE
        }.thenBy { it.platformId })
    val replyParents = buildList {
        addAll(floors.map { it.platformId })
        if (!isThreadRoot(current)) floor?.let { add(it.platformId) }
        if (relation is RecordRelation.ReplyTo) addAll(targetIds)
    }
    val replies = (roots.filter { it.recordType == "comment" } +
        childCopies(replyParents).filter { it.recordType == "comment" } +
        listOfNotNull(current.takeIf { it.recordType == "comment" }))
        .distinctBy { it.platformId }
        .sortedWith(compareBy<UniversalRecord> {
            ForumRecordMetadata.from(it).subFloorNumber?.takeIf { n -> n > 0 } ?: Long.MAX_VALUE
        }.thenBy { it.publishTime.takeIf { time -> time > 0 } ?: Long.MAX_VALUE }
            .thenBy { it.platformId })
    val repliesByParent = replies.groupBy { reply -> reply.relationIds().firstOrNull().orEmpty() }
    val activeReplies = if (floor != null) repliesByParent[floor.platformId].orEmpty()
    else targetIds.flatMap { repliesByParent[it].orEmpty() }.distinctBy { it.platformId }
    return TiebaDetailSnapshot(
        current = current.toDetailRecord(),
        thread = thread?.toDetailRecord(),
        floor = floor?.toDetailRecord(),
        floors = floors.map { it.toDetailRecord() },
        repliesByParent = repliesByParent.mapValues { (_, values) -> values.map { it.toDetailRecord() } },
        replies = activeReplies.map { it.toDetailRecord() }
    )
}
