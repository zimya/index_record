package com.melonhu.indexrecord.logic

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.objectbox.Box
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.PendingRecordSnapshot
import com.melonhu.indexrecord.data.model.PendingRecordSnapshot_
import com.melonhu.indexrecord.data.model.encodeSnapshotRecord
import com.melonhu.indexrecord.data.model.isAuxiliaryNoSnapshot
import com.melonhu.indexrecord.data.model.toSnapshot
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.legacySnapshotKey
import com.melonhu.indexrecord.data.model.recordSnapshot
import java.util.UUID
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.plugin.PluginRecordPatchDto

/** Merge/link reads observe preceding writes; only parse-field completion uses the pre-write chunk view. */
internal interface RecordRepository {
    fun find(platformId: String): UniversalRecord?
    fun findByCanonicalId(canonicalId: String): UniversalRecord? = null
    fun children(parentId: String): List<UniversalRecord>
    fun firstChild(parentId: String): UniversalRecord? = children(parentId).firstOrNull()
    fun unboundZhihuAnswers(): List<UniversalRecord> = findUnbound("zhihu", "answer")
    fun findUnbound(platform: String, recordType: String): List<UniversalRecord> =
        if (platform == "zhihu" && recordType == "answer") unboundZhihuAnswers() else emptyList()
    fun findIds(platformIds: List<String>): List<UniversalRecord>
    fun put(record: UniversalRecord)
    val history: RecordSnapshotStorage? get() = null
}

internal interface RecordSnapshotStorage {
    fun contains(key: String): Boolean
    fun findByKey(key: String): RecordSnapshot? = null
    fun hasIdentity(identity: RecordIdentity): Boolean
    fun append(snapshot: RecordSnapshot)
    fun findRedditVisit(key: String): RecordSnapshot? = null
    fun hasRedditPostSource(identity: RecordIdentity, sourceKey: String): Boolean = false
    fun redditVisitsNear(identity: RecordIdentity, time: Long): List<RecordSnapshot> = emptyList()
    fun findDeferredVisit(key: String): RecordSnapshot? = findRedditVisit(key)
    fun hasDeferredVisitSource(identity: RecordIdentity, sourceKey: String): Boolean = hasRedditPostSource(identity, sourceKey)
    fun deferredVisitsNear(identity: RecordIdentity, prefix: String, time: Long): List<RecordSnapshot> =
        if (prefix == REDDIT_VISIT_KEY_PREFIX) redditVisitsNear(identity, time) else emptyList()
    fun findPending(key: String): PendingRecordSnapshot? = null
    fun putPending(snapshot: PendingRecordSnapshot) {}
    fun pending(): List<PendingRecordSnapshot> = emptyList()
    fun pendingFor(identity: RecordIdentity): List<PendingRecordSnapshot> =
        pending().filter { it.platformId in identity.storageIds() }
    fun removePending(snapshot: PendingRecordSnapshot) {}
}

private class ObjectBoxSnapshotStorage(private val box: Box<RecordSnapshot>) : RecordSnapshotStorage {
    private val pendingBox = box.store.boxFor(PendingRecordSnapshot::class.java)
    override fun findPending(key: String): PendingRecordSnapshot? {
        val query = pendingBox.query().equal(PendingRecordSnapshot_.key, key, CASE_SENSITIVE).build()
        return try { query.findFirst() } finally { query.close() }
    }
    override fun putPending(snapshot: PendingRecordSnapshot) { pendingBox.put(snapshot) }
    override fun pending(): List<PendingRecordSnapshot> = pendingBox.all
    fun prune(now: Long) {
        pendingBox.query(PendingRecordSnapshot_.createdAt.less(now - PENDING_HISTORY_TTL_MILLIS))
            .build().use { it.remove() }
        val excess = pendingBox.count() - MAX_PENDING_HISTORY
        if (excess > 0) {
            val oldest = pendingBox.query().order(PendingRecordSnapshot_.createdAt)
                .order(PendingRecordSnapshot_.key).build().use { it.findIds(0, excess) }
            pendingBox.remove(*oldest)
        }
    }
    override fun pendingFor(identity: RecordIdentity): List<PendingRecordSnapshot> {
        val query = pendingBox.query().`in`(PendingRecordSnapshot_.platformId,
            identity.storageIds().toTypedArray(), CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }
    override fun removePending(snapshot: PendingRecordSnapshot) { pendingBox.remove(snapshot.id) }
    override fun contains(key: String): Boolean {
        val query = box.query().equal(RecordSnapshot_.key, key, CASE_SENSITIVE).build()
        return try { query.count() > 0 } finally { query.close() }
    }
    override fun findByKey(key: String): RecordSnapshot? {
        val query = box.query().equal(RecordSnapshot_.key, key, CASE_SENSITIVE).build()
        return try { query.findFirst() } finally { query.close() }
    }
    override fun hasIdentity(identity: RecordIdentity): Boolean {
        val query = box.query().equal(RecordSnapshot_.platform, identity.platform, CASE_SENSITIVE)
            .equal(RecordSnapshot_.identityId, identity.contentId, CASE_SENSITIVE).build()
        return try { query.count() > 0 } finally { query.close() }
    }
    override fun findRedditVisit(key: String): RecordSnapshot? = findDeferredVisit(key)
    override fun findDeferredVisit(key: String): RecordSnapshot? {
        val query = box.query().startsWith(RecordSnapshot_.key, "$key:source:", CASE_SENSITIVE).build()
        return try { query.findFirst() } finally { query.close() }
    }
    override fun hasRedditPostSource(identity: RecordIdentity, sourceKey: String): Boolean =
        hasDeferredVisitSource(identity, sourceKey)
    override fun hasDeferredVisitSource(identity: RecordIdentity, sourceKey: String): Boolean {
        val query = box.query().equal(RecordSnapshot_.platform, identity.platform, CASE_SENSITIVE)
            .equal(RecordSnapshot_.identityId, identity.contentId, CASE_SENSITIVE)
            .endsWith(RecordSnapshot_.key, ":source:$sourceKey", CASE_SENSITIVE).build()
        return try { query.count() > 0 } finally { query.close() }
    }
    override fun redditVisitsNear(identity: RecordIdentity, time: Long): List<RecordSnapshot> =
        deferredVisitsNear(identity, REDDIT_VISIT_KEY_PREFIX, time)
    override fun deferredVisitsNear(identity: RecordIdentity, prefix: String, time: Long): List<RecordSnapshot> {
        val query = box.query().equal(RecordSnapshot_.platform, identity.platform, CASE_SENSITIVE)
            .equal(RecordSnapshot_.identityId, identity.contentId, CASE_SENSITIVE)
            .startsWith(RecordSnapshot_.key, prefix, CASE_SENSITIVE)
            .between(RecordSnapshot_.captureTime, time - REDDIT_LEGACY_VISIT_WINDOW, time + REDDIT_LEGACY_VISIT_WINDOW).build()
        return try { query.find() } finally { query.close() }
    }
    override fun append(snapshot: RecordSnapshot) { box.put(snapshot) }
}

internal const val PENDING_HISTORY_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000
internal const val MAX_PENDING_HISTORY = 5000

/** Retrying a partial raw must not refresh the pending capture's original retention deadline. */
internal fun prunePendingHistory(history: RecordSnapshotStorage, now: Long) {
    if (history is ObjectBoxSnapshotStorage) return history.prune(now)
    val (expired, retained) = history.pending().partition { it.createdAt < now - PENDING_HISTORY_TTL_MILLIS }
    expired.forEach(history::removePending)
    retained.sortedWith(compareBy<PendingRecordSnapshot> { it.createdAt }.thenBy { it.key })
        .take((retained.size - MAX_PENDING_HISTORY).coerceAtLeast(0))
        .forEach(history::removePending)
}

/** Back up every old X storage role before the first event makes identity-level fallback disappear. */
internal fun archiveLegacyIndex(record: UniversalRecord, repository: RecordRepository, history: RecordSnapshotStorage) =
    archiveLegacyIndexForIdentity(record.identity, repository, history)

internal fun archiveLegacyIndexForIdentity(
    identity: RecordIdentity,
    repository: RecordRepository,
    history: RecordSnapshotStorage
) {
    if (history.hasIdentity(identity)) return
    for (old in repository.findIds(identity.storageIds().toList()).filter { it.identity == identity }) {
        if (isAuxiliaryNoSnapshot(old)) continue
        val key = legacySnapshotKey(old)
        if (!history.contains(key)) history.append(recordSnapshot(key, old, legacy = true))
    }
}

internal class ObjectBoxRecordRepository(
    private val box: Box<UniversalRecord>,
    private val bulkImport: Boolean = false
) : RecordRepository {
    override val history: RecordSnapshotStorage = ObjectBoxSnapshotStorage(box.store.boxFor(RecordSnapshot::class.java))
    private val persistedBatch = LinkedHashSet<Long>()
    private var lastChange = 0L

    // The callers own a serialized ObjectBox write transaction. Read the persisted high
    // water mark once per transaction, including after rollback or process restart.
    private fun stamp(record: UniversalRecord) {
        if (lastChange == 0L) {
            lastChange = box.query().orderDesc(UniversalRecord_.changeId).build().use {
                it.findFirst()?.changeId ?: 0L
            }
        }
        record.changeId = ++lastChange
    }

    fun discardBatch() {
        lastChange = 0
        persistedBatch.clear()
    }

    fun publishBatch() {
        if (lastChange > 0L) RecordStorageEvents.notifyImportCommitted()
    }

    fun drainPersisted(): List<UniversalRecord> {
        if (persistedBatch.isEmpty()) return emptyList()
        val ids = persistedBatch.toList()
        discardBatch()
        return box.get(ids)
    }

    override fun find(platformId: String): UniversalRecord? {
        val query = box.query().equal(UniversalRecord_.platformId, platformId, CASE_SENSITIVE).build()
        return try { query.findFirst() } finally { query.close() }
    }
    override fun findByCanonicalId(canonicalId: String): UniversalRecord? {
        if (canonicalId.isBlank()) return null
        val query = box.query().equal(UniversalRecord_.canonicalId, canonicalId, CASE_SENSITIVE).build()
        return try { query.findFirst() } finally { query.close() }
    }
    override fun children(parentId: String): List<UniversalRecord> {
        val query = box.query().equal(UniversalRecord_.parentId, parentId, CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }
    override fun firstChild(parentId: String): UniversalRecord? {
        val query = box.query().equal(UniversalRecord_.parentId, parentId, CASE_SENSITIVE).build()
        return try { query.findFirst() } finally { query.close() }
    }
    override fun findUnbound(platform: String, recordType: String): List<UniversalRecord> {
        val query = box.query().equal(UniversalRecord_.platform, platform, CASE_SENSITIVE)
            .equal(UniversalRecord_.recordType, recordType, CASE_SENSITIVE)
            .equal(UniversalRecord_.parentId, "", CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }
    override fun unboundZhihuAnswers(): List<UniversalRecord> = findUnbound("zhihu", "answer")
    override fun findIds(platformIds: List<String>): List<UniversalRecord> {
        if (platformIds.isEmpty()) return emptyList()
        val query = box.query().`in`(UniversalRecord_.platformId, platformIds.distinct().toTypedArray(), CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }
    override fun put(record: UniversalRecord) {
        // afterPut can update an uncaptured legacy row too; freeze its old value before that write.
        archiveLegacyIndex(record, this, history)
        record.modifiedAt = maxOf(System.currentTimeMillis(), record.modifiedAt)
        stamp(record)
        box.put(record)
        if (!bulkImport && record.id > 0L) {
            persistedBatch.add(record.id)
        }
    }

    fun putRawBatch(records: List<UniversalRecord>) {
        if (records.isEmpty()) return
        records.forEach(::stamp)
        box.put(records)
        if (bulkImport) return
        for (record in records) {
            if (record.id > 0L) {
                persistedBatch.add(record.id)
            }
        }
    }
}

/** Hooks deliberately straddle generic merging: body policy first, metadata policy last, links after put. */
internal interface PlatformPersistence {
    val preserveGenericContent: Boolean get() = true
    fun shouldSnapshot(record: UniversalRecord, captured: UniversalRecord): Boolean = true
    fun complete(record: UniversalRecord, repository: RecordRepository) {}
    fun completeChunk(records: List<UniversalRecord>, repository: RecordRepository) {
        records.forEach { complete(it, repository) }
    }
    fun completeFailure(error: Exception, repository: RecordRepository) {}
    fun completeEvidence(evidence: CompletionEvidence, repository: RecordRepository) {}
    fun mergeBody(existing: UniversalRecord, incoming: UniversalRecord) {}
    fun mergeExtra(existing: UniversalRecord, incoming: UniversalRecord) {}
    fun afterPut(record: UniversalRecord, repository: RecordRepository) {}
}

/** Platform-owned capture evidence; the coordinator only routes it. */
internal interface CompletionEvidence {
    val platform: String
}

/** Process-lifetime collaborators own their completion state, independently of database rollback. */
internal class RecordPersistenceContext {
    internal val platforms: Map<String, PlatformPersistence> = defaultPersistencePlatforms()

    fun clearCaches() {
        (platforms["douban"] as? DoubanPersistence)?.clearCache()
    }
}

internal enum class ImportRecordOutcome { INSERTED, MERGED, UNCHANGED }

internal class RecordPersistence(
    private val repository: RecordRepository,
    context: RecordPersistenceContext = RecordPersistenceContext(),
    private val platforms: Map<String, PlatformPersistence> = context.platforms
) {
    /** Preserve parse-before-write visibility: no completion sees a newly written row in this chunk. */
    fun completeChunk(records: List<UniversalRecord>) {
        records.groupBy { it.platform }.forEach { (name, items) ->
            (platforms[name] ?: DefaultPersistence).completeChunk(items, repository)
        }
    }

    /** Failure evidence is completed before logging/consuming the raw, without writing partial records. */
    fun completeFailure(error: Exception) {
        platforms.values.forEach { it.completeFailure(error, repository) }
    }

    fun complete(evidence: CompletionEvidence) {
        (platforms[evidence.platform] ?: DefaultPersistence).completeEvidence(evidence, repository)
    }

    fun persist(record: UniversalRecord) {
        val captured = record.copy()
        (platforms[record.platform] ?: DefaultPersistence).complete(record, repository)
        persistCompleted(record, captured)
    }

    fun captureDeferredVisits(rawId: Long, records: List<UniversalRecord>, visits: List<DeferredReadVisit>, now: Long, eventId: String? = null) {
        repository.history?.let { history ->
            DeferredVisitCorrelator(
                history = history,
                beforeAppend = { archiveLegacyIndex(it, repository, history) },
                onAdmitted = { updateIndex(it.copy(id = 0L)) }
            ).accept(rawId, records, visits, now, eventId)
        }
    }

    fun captureRedditPostVisits(rawId: Long, records: List<UniversalRecord>, visits: List<RedditReadVisit>, now: Long) {
        captureDeferredVisits(
            rawId = rawId,
            records = records,
            visits = visits.map { DeferredReadVisit("reddit", it.postId, it.token, it.captureTime) },
            now = now
        )
    }

    /** Comments retain per-capture history; main posts use one snapshot per detail visit. */
    fun stageRedditHistory(
        rawId: Long, records: List<UniversalRecord>, now: Long = System.currentTimeMillis()
    ): Set<RecordIdentity> {
        val history = repository.history ?: return emptySet()
        val replayed = mutableSetOf<RecordIdentity>()
        val occurrences = mutableMapOf<Pair<String, String>, Int>()
        for (record in records) {
            if (record.platform != "reddit" || record.platformId.isBlank() || record.recordType == "post") continue
            val role = record.platform to record.platformId
            val occurrence = occurrences.getOrDefault(role, 0)
            occurrences[role] = occurrence + 1
            val key = rawSnapshotKey(rawId, record, occurrence)
            if (history.contains(key)) {
                replayed.add(record.identity)
                continue
            }
            if (history.findPending(key) != null) continue
            history.putPending(PendingRecordSnapshot(
                key = key, platformId = record.platformId, captureTime = record.captureTime,
                recordJson = encodeSnapshotRecord(record), createdAt = now
            ))
        }
        prunePendingHistory(history, now)
        return replayed
    }

    /** Release all admitted identities' original captures; the synthetic value updates only the index. */
    fun persistRedditAdmitted(record: UniversalRecord, knownCapture: Boolean = false) {
        if (record.recordType == "post") {
            // Auxiliary shells still update an existing index, but cannot create an empty
            // first record which would later be archived as a spurious legacy snapshot.
            if (hasRedditPostBody(record) || repository.find(record.platformId) != null) updateIndex(record)
            return
        }
        repository.history?.let { history ->
            val pending = history.pendingFor(record.identity)
            archiveLegacyIndex(record, repository, history)
            for (snapshot in pending) {
                if (!history.contains(snapshot.key)) history.append(snapshot.toSnapshot())
                history.removePending(snapshot)
            }
            if (pending.isEmpty() && !knownCapture) {
                // Pre-upgrade RedditPendingRecord contains only a synthetic value, not a real capture.
                val key = "legacy:reddit-buffer:${record.platformId}"
                if (!history.contains(key)) history.append(recordSnapshot(key, record, legacy = true))
            }
        }
        updateIndex(record)
    }

    fun applyPatch(patch: PluginRecordPatchDto) {
        val targets: List<UniversalRecord> = when {
            patch.platformId.isNotBlank() -> listOfNotNull(
                repository.find(patch.platformId) ?: repository.findByCanonicalId(patch.platformId)
            )
            patch.matchParentId.isNotBlank() -> repository.children(patch.matchParentId).filter {
                patch.matchRecordType.isBlank() || it.recordType == patch.matchRecordType
            }
            patch.matchRecordType.isNotBlank() && patch.matchExtraKey.isNotBlank() -> {
                repository.findUnbound(patch.platform, patch.matchRecordType).filter { rec ->
                    val actual = runCatching { metadata(rec).text(patch.matchExtraKey) }.getOrDefault("")
                    actual == patch.matchExtraValue
                }
            }
            else -> emptyList()
        }
        val extraToMerge = patch.mergeExtraJson?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        }
        for (existing in targets) {
            if (patch.platform.isNotBlank() && existing.platform != patch.platform) continue
            var modified = false
            if (!patch.setTitle.isNullOrBlank() && existing.title != patch.setTitle) {
                existing.title = patch.setTitle
                modified = true
            } else if (!patch.fillMissingTitle.isNullOrBlank() && existing.title.isBlank()) {
                existing.title = patch.fillMissingTitle
                modified = true
            }
            if (!patch.setParentId.isNullOrBlank() && existing.parentId != patch.setParentId) {
                existing.parentId = patch.setParentId
                modified = true
            } else if (!patch.fillMissingParentId.isNullOrBlank() && existing.parentId.isBlank()) {
                existing.parentId = patch.fillMissingParentId
                modified = true
            }
            if (extraToMerge != null && extraToMerge.size() > 0) {
                val base = runCatching { metadata(existing) }.getOrElse { JsonObject() }
                val beforeJson = base.toString()
                for ((k, v) in extraToMerge.entrySet()) {
                    if (k == "_std" && v.isJsonObject) {
                        val mergedStd = base.getAsJsonObject("_std")?.deepCopy() ?: JsonObject()
                        mergeStdJsonObject(
                            existingStd = mergedStd,
                            incomingStd = v.asJsonObject,
                            keptOldFullBody = false,
                            preserveNonAuxiliary = false,
                            upgradedFromAuxiliary = false
                        )
                        base.add("_std", mergedStd)
                    } else if (!isJsonValueEmpty(v)) {
                        base.add(k, v.deepCopy())
                    }
                }
                val afterJson = base.toString()
                if (afterJson != beforeJson) {
                    existing.extraMetadata = afterJson
                    modified = true
                }
            }
            if (modified) {
                existing.modifiedAt = maxOf(System.currentTimeMillis(), existing.modifiedAt + 1)
                repository.put(existing)
            }
        }
    }

    /** Must run in the caller's raw-delete transaction. Completion/merge/afterPut never own the payload. */
    fun persistCompleted(
        record: UniversalRecord,
        captured: UniversalRecord = record.copy(),
        captureKey: String = "capture:${UUID.randomUUID()}",
        upsertOnly: Boolean = false
    ) {
        val platform = platforms[record.platform] ?: DefaultPersistence
        val deferredVisit = isDeferredVisitRecord(record) || isDeferredVisitRecord(captured)
        val effectiveUpsertOnly = upsertOnly || deferredVisit
        val allowSnapshot = if (isAuxiliaryNoSnapshot(record) || isAuxiliaryNoSnapshot(captured)) {
            false
        } else {
            platform.shouldSnapshot(record, captured)
        }
        if (!effectiveUpsertOnly && allowSnapshot) {
            repository.history?.let { history ->
                if (!history.contains(captureKey)) {
                    archiveLegacyIndex(captured, repository, history)
                    history.append(recordSnapshot(captureKey, captured))
                }
            }
        }
        // For DEFERRED_CORRELATE records (e.g. Reddit READ mode), do not create a brand-new index row
        // for unread feed previews before DeferredVisitCorrelator admits a real visit; still enrich
        // already-indexed records when updated payloads arrive.
        if (deferredVisit && repository.find(record.platformId) == null) {
            return
        }
        updateIndex(record)
    }

    private fun compareCapture(a: UniversalRecord, b: UniversalRecord): Int {
        val time = a.captureTime.compareTo(b.captureTime)
        return if (time != 0) time else a.publishTime.compareTo(b.publishTime)
    }

    fun mergeImportedRecord(incoming: UniversalRecord): ImportRecordOutcome {
        val platform = platforms[incoming.platform] ?: DefaultPersistence
        val existing = repository.find(incoming.platformId)
        if (existing == null) {
            val candidate = incoming.copy(id = 0L)
            platform.complete(candidate, repository)
            repository.put(candidate)
            platform.afterPut(candidate, repository)
            return ImportRecordOutcome.INSERTED
        }
        val order = compareCapture(incoming, existing)
        val incomingIsNewer = order > 0 || (order == 0 && incoming.modifiedAt > existing.modifiedAt)
        val older = if (incomingIsNewer) existing else incoming
        val merged = (if (incomingIsNewer) incoming else existing).copy(id = existing.id)
        mergeFields(platform, older, merged)
        if (merged == existing) return ImportRecordOutcome.UNCHANGED
        repository.put(merged)
        platform.afterPut(merged, repository)
        return ImportRecordOutcome.MERGED
    }

    private fun updateIndex(record: UniversalRecord) {
        val platform = platforms[record.platform] ?: DefaultPersistence
        val existing = repository.find(record.platformId)
        if (existing != null) {
            record.id = existing.id
            if (compareCapture(record, existing) < 0 && !isAuxiliaryNoSnapshot(existing)) {
                val latest = existing.copy()
                mergeFields(platform, record, latest)
                if (latest != existing) {
                    latest.modifiedAt = maxOf(System.currentTimeMillis(), existing.modifiedAt + 1)
                    repository.put(latest)
                    platform.afterPut(latest, repository)
                }
                return
            }
            mergeFields(platform, existing, record)
            record.modifiedAt = maxOf(System.currentTimeMillis(), existing.modifiedAt + 1)
        }
        repository.put(record)
        platform.afterPut(record, repository)
    }

    private fun mergeFields(platform: PlatformPersistence, older: UniversalRecord, target: UniversalRecord) {
        val oldAux = isAuxiliaryNoSnapshot(older)
        val newAux = isAuxiliaryNoSnapshot(target)
        val preserveNonAuxiliary = !oldAux && newAux
        val upgradedFromAuxiliary = oldAux && !newAux

        val policy = if (preserveNonAuxiliary) {
            declaredMergePolicy(older)
        } else {
            declaredMergePolicy(target) ?: declaredMergePolicy(older)
        }
        val hasStd = hasStdMetadata(older) || hasStdMetadata(target)
        val bodyResult = applyDeclarativeMergeBody(policy, older, target, preserveNonAuxiliary)
        if (!bodyResult.handled) {
            platform.mergeBody(older, target)
        }
        if (preserveNonAuxiliary && older.sourceUrl.isNotBlank()) {
            target.sourceUrl = older.sourceUrl
        }
        if (target.parentId.isBlank()) target.parentId = older.parentId
        if (target.canonicalId.isNullOrBlank()) target.canonicalId = older.canonicalId
        if (target.rootId.isNullOrBlank()) target.rootId = older.rootId
        if (target.relationKind.isNullOrBlank()) target.relationKind = older.relationKind
        if (target.title.isBlank()) target.title = older.title
        if ((bodyResult.handled || platform.preserveGenericContent) && (target.content.isBlank() || (target.recordType == "subject" && target.content == target.title))) {
            if (older.content.isNotBlank() && !(older.recordType == "subject" && older.content == older.title)) {
                target.content = older.content
                target.contentFormat = older.contentFormat
            }
        }
        if (target.authorId.isBlank()) target.authorId = older.authorId
        if (target.authorName.isBlank()) target.authorName = older.authorName
        if (target.authorAvatar.isBlank()) target.authorAvatar = older.authorAvatar
        if (target.sourceUrl.isBlank()) target.sourceUrl = older.sourceUrl
        if (target.sourceApp.isNullOrBlank() && !older.sourceApp.isNullOrBlank()) target.sourceApp = older.sourceApp
        target.publishTime = maxOf(older.publishTime, target.publishTime)
        target.captureTime = maxOf(older.captureTime, target.captureTime)

        if (bodyResult.handled || hasStd || platform === DefaultPersistence) {
            applyDeclarativeMergeExtra(
                older = older,
                target = target,
                keptOldFullBody = bodyResult.keptOldFullBody,
                preserveMediaComplete = bodyResult.preserveMediaComplete,
                preserveNonAuxiliary = preserveNonAuxiliary,
                upgradedFromAuxiliary = upgradedFromAuxiliary
            )
        } else {
            platform.mergeExtra(older, target)
        }
    }

    private fun hasStdMetadata(record: UniversalRecord): Boolean =
        record.extraMetadata.contains("\"_std\"")

    private fun declaredMergePolicy(record: UniversalRecord): String? = runCatching {
        if (!hasStdMetadata(record)) null
        else metadata(record).getAsJsonObject("_std")
            ?.get("merge_policy")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.trim()
            ?.uppercase()
            ?.takeIf { it.isNotBlank() && it != "DEFAULT" }
    }.getOrNull()

    private data class DeclarativeBodyResult(
        val handled: Boolean,
        val keptOldFullBody: Boolean = false,
        val preserveMediaComplete: Boolean = false
    )

    private fun applyDeclarativeMergeBody(
        policy: String?,
        older: UniversalRecord,
        target: UniversalRecord,
        preserveNonAuxiliary: Boolean
    ): DeclarativeBodyResult {
        if (preserveNonAuxiliary) {
            if (older.content.isNotBlank()) {
                target.content = older.content
                target.contentFormat = older.contentFormat
            }
            return DeclarativeBodyResult(handled = true, keptOldFullBody = true)
        }
        if (policy == null) return DeclarativeBodyResult(handled = false)
        return when (policy) {
            "PREFER_LONGER_BODY" -> {
                // Preserve comment role when a previously recorded comment is re-captured from a feed as thread/post.
                if (older.recordType == "comment" &&
                    (target.parentId.isNotBlank() || older.parentId.isNotBlank()) &&
                    target.recordType in setOf("thread", "post")
                ) {
                    target.recordType = "comment"
                }
                // Preserve Tieba structured preview/content_segments merge semantics when present.
                val hasTiebaSegments = older.extraMetadata.contains("\"content_segments\"") ||
                    target.extraMetadata.contains("\"content_segments\"") ||
                    older.extraMetadata.contains("\"is_preview\"") ||
                    target.extraMetadata.contains("\"is_preview\"")
                if (hasTiebaSegments) {
                    val body = TiebaMergeHelpers.mergeRecordContent(older, target)
                    target.content = body.content
                    target.contentFormat = body.contentFormat
                    return DeclarativeBodyResult(handled = true)
                }
                if (older.content.isNotBlank() && (target.content.isBlank() || older.content.length > target.content.length)) {
                    target.content = older.content
                    target.contentFormat = older.contentFormat
                }
                DeclarativeBodyResult(handled = true)
            }
            "PRESERVE_FULL_BODY" -> {
                // Preserve Reddit independent text + media split merge semantics when present.
                val hasRedditSplitBody = older.extraMetadata.contains("\"body_source\"") ||
                    target.extraMetadata.contains("\"body_source\"") ||
                    older.extraMetadata.contains("\"media_markdown\"") ||
                    target.extraMetadata.contains("\"media_markdown\"")
                if (hasRedditSplitBody) {
                    val oldFull = hasCompleteDeferredBody(older)
                    val newFull = hasCompleteDeferredBody(target)
                    RedditMergeHelpers.mergeRecord(older, target)
                    return DeclarativeBodyResult(
                        handled = true,
                        keptOldFullBody = oldFull && !newFull,
                        preserveMediaComplete = true
                    )
                }
                val oldFull = hasCompleteDeferredBody(older) ||
                    runCatching { metadata(older).get("full_text")?.asBoolean == true }.getOrDefault(false)
                val newFull = hasCompleteDeferredBody(target) ||
                    runCatching { metadata(target).get("full_text")?.asBoolean == true }.getOrDefault(false)
                val keepOld = older.content.isNotBlank() && (
                    target.content.isBlank() ||
                        (oldFull && !newFull) ||
                        (oldFull == newFull && older.content.length > target.content.length)
                )
                if (keepOld) {
                    target.content = older.content
                    target.contentFormat = older.contentFormat
                }
                DeclarativeBodyResult(handled = true, keptOldFullBody = keepOld && oldFull && !newFull)
            }
            "MERGE_EXTRA_NON_EMPTY", "NO_SNAPSHOT_AUXILIARY" -> DeclarativeBodyResult(handled = true)
            else -> DeclarativeBodyResult(handled = false)
        }
    }

    private fun applyDeclarativeMergeExtra(
        older: UniversalRecord,
        target: UniversalRecord,
        keptOldFullBody: Boolean,
        preserveMediaComplete: Boolean,
        preserveNonAuxiliary: Boolean,
        upgradedFromAuxiliary: Boolean
    ) {
        val oldMeta = runCatching { metadata(older) }.getOrNull() ?: return
        val newMeta = runCatching { metadata(target) }.getOrNull() ?: return

        // If Tieba structured keys exist, preserve TiebaMergeHelpers base merge before applying _std deep merge.
        val hasTiebaExtra = oldMeta.has("content_segments") || newMeta.has("content_segments") ||
            oldMeta.has("is_preview") || newMeta.has("is_preview")
        val merged: JsonObject = if (hasTiebaExtra) {
            runCatching {
                JsonParser.parseString(TiebaMergeHelpers.mergeExtra(older.extraMetadata, target.extraMetadata)).asJsonObject
            }.getOrElse { oldMeta.deepCopy() }
        } else {
            oldMeta.deepCopy()
        }

        if (upgradedFromAuxiliary) {
            merged.remove("is_auxiliary")
            merged.remove("is_feed_response")
        }

        for ((key, value) in newMeta.entrySet()) {
            when {
                key == "_std" && value.isJsonObject -> {
                    val mergedStd = oldMeta.getAsJsonObject("_std")?.deepCopy() ?: JsonObject()
                    mergeStdJsonObject(
                        existingStd = mergedStd,
                        incomingStd = value.asJsonObject,
                        keptOldFullBody = keptOldFullBody,
                        preserveNonAuxiliary = preserveNonAuxiliary,
                        upgradedFromAuxiliary = upgradedFromAuxiliary
                    )
                    merged.add("_std", mergedStd)
                }
                hasTiebaExtra -> {
                    // Already merged by TiebaMergeHelpers above
                }
                preserveNonAuxiliary && (key == "is_auxiliary" || key == "is_feed_response") -> {
                    // Never pollute a full record with auxiliary markers
                }
                keptOldFullBody && key in FULL_BODY_GUARD_KEYS && !(preserveMediaComplete && key == "media_complete") -> {
                    // Preserve old full-body indicators, except media_complete reconciled by RedditMergeHelpers.
                }
                key == "answer_refs" && value.isJsonArray -> {
                    mergeJsonArrayById(merged, newMeta, "answer_refs")
                }
                isMonotonicCountKey(key) -> {
                    mergeMaxNumericProperty(merged, key, value)
                }
                isPositiveRatingKey(key) -> {
                    if (!isJsonValueEmptyOrZero(value) || !merged.has(key)) {
                        merged.add(key, value.deepCopy())
                    }
                }
                !isJsonValueEmpty(value) -> {
                    merged.add(key, value.deepCopy())
                }
            }
        }
        target.extraMetadata = merged.toString()
    }

    private fun mergeStdJsonObject(
        existingStd: JsonObject,
        incomingStd: JsonObject,
        keptOldFullBody: Boolean,
        preserveNonAuxiliary: Boolean,
        upgradedFromAuxiliary: Boolean
    ) {
        if (upgradedFromAuxiliary) {
            val existingPolicy = existingStd.get("merge_policy")?.takeIf { it.isJsonPrimitive }?.asString
            if (existingPolicy.equals("NO_SNAPSHOT_AUXILIARY", ignoreCase = true)) {
                existingStd.remove("merge_policy")
            }
        }
        for ((sk, sv) in incomingStd.entrySet()) {
            when {
                sk == "merge_policy" && preserveNonAuxiliary -> {
                    // Never overwrite a full record's merge_policy with NO_SNAPSHOT_AUXILIARY
                }
                sk == "body_complete" && keptOldFullBody -> {
                    // Keep body_complete = true when old full body was preserved
                }
                sk == "subject" && sv.isJsonObject -> {
                    val existingSub = existingStd.getAsJsonObject("subject")?.deepCopy() ?: JsonObject()
                    for ((fk, fv) in sv.asJsonObject.entrySet()) {
                        if (!isJsonValueEmptyOrZero(fv)) existingSub.add(fk, fv.deepCopy())
                    }
                    existingStd.add("subject", existingSub)
                }
                sk == "qa" && sv.isJsonObject -> {
                    val existingQa = existingStd.getAsJsonObject("qa")?.deepCopy() ?: JsonObject()
                    mergeQaJsonObject(existingQa, sv.asJsonObject)
                    existingStd.add("qa", existingQa)
                }
                sk == "ref_target" && sv.isJsonObject -> {
                    val existingRef = existingStd.getAsJsonObject("ref_target")?.deepCopy() ?: JsonObject()
                    for ((fk, fv) in sv.asJsonObject.entrySet()) {
                        if (!isJsonValueEmpty(fv)) existingRef.add(fk, fv.deepCopy())
                    }
                    existingStd.add("ref_target", existingRef)
                }
                isMonotonicCountKey(sk) -> {
                    mergeMaxNumericProperty(existingStd, sk, sv)
                }
                isPositiveRatingKey(sk) -> {
                    if (!isJsonValueEmptyOrZero(sv) || !existingStd.has(sk)) {
                        existingStd.add(sk, sv.deepCopy())
                    }
                }
                !isJsonValueEmpty(sv) -> existingStd.add(sk, sv.deepCopy())
            }
        }
    }

    private fun mergeMaxNumericProperty(target: JsonObject, key: String, incoming: com.google.gson.JsonElement) {
        if (!incoming.isJsonPrimitive || !incoming.asJsonPrimitive.isNumber) {
            if (!isJsonValueEmpty(incoming)) target.add(key, incoming.deepCopy())
            return
        }
        val oldVal = target.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
        val newVal = incoming.asLong
        if (oldVal == null || newVal > 0L || newVal >= oldVal) {
            target.addProperty(key, newVal)
        }
    }

    private fun isMonotonicCountKey(key: String): Boolean =
        key.endsWith("_count") || key in MONOTONIC_COUNT_KEYS

    private fun isPositiveRatingKey(key: String): Boolean =
        key in POSITIVE_RATING_KEYS

    companion object {
        private val FULL_BODY_GUARD_KEYS = setOf(
            "body_complete", "full_text", "media_complete", "body_source"
        )
        private val MONOTONIC_COUNT_KEYS = setOf(
            "like", "reply", "view", "favorite", "share", "danmaku", "coin",
            "lights", "replies", "vote_good", "vote_bad", "page"
        )
        private val POSITIVE_RATING_KEYS = setOf(
            "rating_value", "rating_stars", "rating_count", "star_rating"
        )
    }

    private fun mergeQaJsonObject(target: JsonObject, incoming: JsonObject) {
        incoming.get("excerpt")?.takeIf { !isJsonValueEmpty(it) }?.let { target.add("excerpt", it) }
        mergeJsonArrayById(target, incoming, "topics")
        mergeJsonArrayById(target, incoming, "answerRefs")
    }

    private fun mergeJsonArrayById(target: JsonObject, incoming: JsonObject, key: String) {
        val existingArr = target.getAsJsonArray(key)
        val incomingArr = incoming.getAsJsonArray(key)
        if (incomingArr == null || incomingArr.size() == 0) return
        val byId = LinkedHashMap<String, JsonObject>()
        existingArr?.forEach { el ->
            if (el.isJsonObject) {
                val obj = el.asJsonObject
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                if (id.isNotBlank()) byId[id] = obj.deepCopy()
            }
        }
        incomingArr.forEach { el ->
            if (el.isJsonObject) {
                val obj = el.asJsonObject
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                if (id.isNotBlank()) {
                    val prev = byId[id]
                    if (prev == null) {
                        byId[id] = obj.deepCopy()
                    } else {
                        for ((fk, fv) in obj.entrySet()) {
                            if (!isJsonValueEmptyOrZero(fv)) prev.add(fk, fv)
                        }
                    }
                }
            }
        }
        val merged = com.google.gson.JsonArray()
        byId.values.forEach { merged.add(it) }
        target.add(key, merged)
    }

    private fun isJsonValueEmptyOrZero(value: com.google.gson.JsonElement): Boolean {
        if (isJsonValueEmpty(value)) return true
        if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
            return value.asDouble == 0.0
        }
        return false
    }

    private fun isJsonValueEmpty(value: com.google.gson.JsonElement): Boolean =
        value.isJsonNull ||
            (value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isBlank()) ||
            (value.isJsonArray && value.asJsonArray.size() == 0) ||
            (value.isJsonObject && value.asJsonObject.size() == 0)
}

private object DefaultPersistence : PlatformPersistence
private object WeiboPersistence : PlatformPersistence {
    override fun mergeBody(existing: UniversalRecord, incoming: UniversalRecord) = mergeWeiboRecord(existing, incoming)
}
private object ThreadsPersistence : PlatformPersistence {
    override fun mergeBody(existing: UniversalRecord, incoming: UniversalRecord) = ThreadsMergeHelpers.mergeRecord(existing, incoming)
}
private object BlueskyPersistence : PlatformPersistence {
    override fun mergeBody(existing: UniversalRecord, incoming: UniversalRecord) = BlueskyMergeHelpers.mergeRecord(existing, incoming)
}
private object RedditPersistence : PlatformPersistence {
    override val preserveGenericContent = false
    override fun mergeBody(existing: UniversalRecord, incoming: UniversalRecord) = RedditMergeHelpers.mergeRecord(existing, incoming)
}
private object TiebaPersistence : PlatformPersistence {
    override fun mergeExtra(existing: UniversalRecord, incoming: UniversalRecord) {
        val body = TiebaMergeHelpers.mergeRecordContent(existing, incoming)
        incoming.content = body.content
        incoming.contentFormat = body.contentFormat
        incoming.extraMetadata = TiebaMergeHelpers.mergeExtra(existing.extraMetadata, incoming.extraMetadata)
    }
}
private object XiaoheihePersistence : PlatformPersistence {
    override fun mergeExtra(existing: UniversalRecord, incoming: UniversalRecord) {
        val prev = runCatching { metadata(existing) }.getOrNull() ?: return
        val next = runCatching { metadata(incoming) }.getOrNull() ?: return
        for ((key, value) in prev.entrySet()) {
            if (!next.has(key) || next.get(key).isJsonNull) {
                next.add(key, value)
            }
        }
        incoming.extraMetadata = next.toString()
    }
}
private fun metadata(record: UniversalRecord): JsonObject = JsonParser.parseString(record.extraMetadata).asJsonObject
private fun JsonObject.text(key: String): String = get(key)?.asString ?: ""

private object ZhihuPersistence : PlatformPersistence {
    override fun shouldSnapshot(record: UniversalRecord, captured: UniversalRecord): Boolean {
        if (ZhihuQuestionHelpers.isAuxiliaryQuestion(record) || ZhihuQuestionHelpers.isAuxiliaryQuestion(captured)) {
            return false
        }
        return true
    }
    override fun complete(record: UniversalRecord, repository: RecordRepository) {
        if (record.recordType != "answer" || record.parentId.isNotBlank()) return
        val questionId = runCatching { metadata(record).text("question_id") }.getOrDefault("")
        if (questionId.isBlank()) return
        val questionPlatformId = "zhihu_question_$questionId"
        // A question_id alone is not a parent: bind only to an already persisted question.
        if (repository.find(questionPlatformId) != null) record.parentId = questionPlatformId
    }
    override fun mergeExtra(existing: UniversalRecord, incoming: UniversalRecord) {
        if (incoming.recordType == "question") {
            incoming.extraMetadata = ZhihuQuestionHelpers.mergeQuestionExtra(existing.extraMetadata, incoming.extraMetadata)
        }
    }
    override fun afterPut(record: UniversalRecord, repository: RecordRepository) {
        if (record.recordType != "question") return
        val qid = runCatching { metadata(record).text("question_id") }.getOrDefault("")
        if (qid.isNotBlank()) {
            for (answer in repository.unboundZhihuAnswers()) {
                val answerQid = runCatching { metadata(answer).text("question_id") }.getOrDefault("")
                if (answerQid == qid) {
                    answer.parentId = record.platformId
                    repository.put(answer)
                }
            }
        }
        val answerIds = runCatching { ZhihuQuestionHelpers.extractAnswerIdsFromQuestionExtra(record.extraMetadata) }.getOrDefault(emptyList())
        for (answer in repository.findIds(answerIds.map { "zhihu_answer_$it" })) {
            if (answer.parentId.isBlank()) {
                answer.parentId = record.platformId
                repository.put(answer)
            }
        }
    }
}

private fun defaultPersistencePlatforms(): Map<String, PlatformPersistence> = mapOf(
    "weibo" to WeiboPersistence, "threads" to ThreadsPersistence, "bluesky" to BlueskyPersistence, "reddit" to RedditPersistence,
    "zhihu" to ZhihuPersistence, "douban" to DoubanPersistence(),
    "tieba" to TiebaPersistence, "twitter" to TwitterPersistence, "xiaoheihe" to XiaoheihePersistence
)
