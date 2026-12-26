package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.logic.streamById
import com.melonhu.indexrecord.data.model.SnapshotStatsEntry
import kotlinx.coroutines.flow.emitAll
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.decodeSnapshotStatsEntry
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.legacySnapshotKey
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.data.model.toEntity
import com.melonhu.indexrecord.data.model.toRecord
import com.melonhu.indexrecord.logic.ComputedStatsBundle
import com.melonhu.indexrecord.logic.DualStatsAccumulator
import com.melonhu.indexrecord.logic.StatsWeekStart
import com.melonhu.indexrecord.logic.WordCountUtils
import com.melonhu.indexrecord.logic.ZhihuQuestionHelpers
import java.time.ZoneId
import java.util.concurrent.Callable


internal data class HistoricalRecord(val key: String, val record: DetailRecord, val legacy: Boolean)

internal class RecordHistoryRepository(private val store: BoxStore = ObjectBox.store) {
    fun observe(record: UniversalRecord): Flow<List<HistoricalRecord>> =
        observeResult(record).mapNotNull { it.getOrNull() }

    fun observeResult(record: UniversalRecord): Flow<Result<List<HistoricalRecord>>> {
        val identity = record.identity
        return observeHistory {
            assembleRecordHistory(snapshots(identity), indexes(identity), identity)
        }
    }

    /** All events, not distinct content: legacy fallback is replaced by its frozen backup, never dropped. */
    fun observeAll(): Flow<List<UniversalRecord>> = observeAllResult().mapNotNull { it.getOrNull() }

    fun observeAllResult(): Flow<Result<List<UniversalRecord>>> = observeHistory {
        assembleAllHistoricalRecords(snapshots(), indexes())
    }

    /** Each collector owns its cache. Persisted snapshots are append-only, current rows use changeId. */
    fun observeStatsResult(
        zone: ZoneId = ZoneId.systemDefault(),
        weeks: Int = 52,
        weekStart: StatsWeekStart = StatsWeekStart.SUNDAY
    ): Flow<Result<ComputedStatsBundle>> = kotlinx.coroutines.flow.flow {
        var cache: StatsCache? = null
        emitAll(observeHistory {
            val active = cache?.takeIf { it.isCurrent(store) } ?: StatsCache(zone, weeks, weekStart)
            cache = null // a failed read must never leave a partially accumulated result
            active.read(store).also { cache = active }
        })
    }

    private fun snapshots() = store.boxFor(RecordSnapshot::class.java).all
    private fun indexes() = store.boxFor(UniversalRecord::class.java).all

    private fun snapshots(identity: RecordIdentity): List<RecordSnapshot> {
        val query = store.boxFor(RecordSnapshot::class.java).query()
            .equal(RecordSnapshot_.platform, identity.platform, CASE_SENSITIVE)
            .equal(RecordSnapshot_.identityId, identity.contentId, CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }

    private fun indexes(identity: RecordIdentity): List<UniversalRecord> {
        val query = store.boxFor(UniversalRecord::class.java).query()
            .equal(UniversalRecord_.platform, identity.platform, CASE_SENSITIVE)
            .`in`(UniversalRecord_.platformId, identity.storageIds().toTypedArray(), CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }

    private fun <T : Any> observeHistory(read: () -> T): Flow<Result<T>> = callbackFlow {
        val captures = store.subscribe(RecordSnapshot::class.java).onlyChanges().observer { trySend(Unit) }
        val current = store.subscribe(UniversalRecord::class.java).onlyChanges().observer { trySend(Unit) }
        trySend(Unit)
        awaitClose { captures.cancel(); current.cancel() }
    }.conflate().readHistorySnapshots {
        com.melonhu.indexrecord.plugin.PluginDiscoveryManager.awaitDiscovery()
        store.callInReadTx(Callable { read() })
    }.flowOn(Dispatchers.IO)
}

/** Publish read errors without ending the subscription; the next invalidation can recover. */
internal fun <T : Any> Flow<Unit>.readHistorySnapshots(read: () -> T): Flow<Result<T>> = map {
    try {
        Result.success(read())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
}

internal fun assembleRecordHistory(
    snapshots: List<RecordSnapshot>, indexes: List<UniversalRecord>, identity: RecordIdentity
): List<HistoricalRecord> = immutableList(historyEntries(
    snapshots.filter { it.platform == identity.platform && it.identityId == identity.contentId },
    indexes.filter { it.identity == identity }
).sortedWith(compareByDescending<HistoricalRecord> { it.record.captureTime }.thenBy { it.key }))

internal fun assembleAllHistoricalRecords(
    snapshots: List<RecordSnapshot>, indexes: List<UniversalRecord>
): List<UniversalRecord> = immutableList(historyEntries(snapshots, indexes)
    .sortedWith(compareByDescending<HistoricalRecord> { it.record.captureTime }.thenBy { it.key })
    .map { it.record.toEntity() })

private class StatsCache(private val zone: ZoneId, private val weeks: Int, private val weekStart: StatsWeekStart) {
    private val today = java.time.LocalDate.now(zone)
    private val registry = com.melonhu.indexrecord.plugin.DynamicPlatformRegistry.current
    private val captures = HistoricalStatsBuilder(weeks, zone, weekStart)
    private val legacy = HashMap<Long, Pair<RecordIdentity, SnapshotStatsEntry>>()
    private var lastSnapshot = 0L
    private var lastChange = 0L
    private var lastRecord = 0L
    private var initialized = false

    fun isCurrent(store: BoxStore): Boolean =
        today == java.time.LocalDate.now(zone) &&
            registry === com.melonhu.indexrecord.plugin.DynamicPlatformRegistry.current &&
            (lastSnapshot == 0L || store.boxFor(RecordSnapshot::class.java).contains(lastSnapshot)) &&
            (lastRecord == 0L || store.boxFor(UniversalRecord::class.java).contains(lastRecord))

    fun read(store: BoxStore): ComputedStatsBundle {
        store.boxFor(RecordSnapshot::class.java).streamById(RecordSnapshot_.id, { it.id }, lastSnapshot) {
            captures.addSnapshot(it)
            lastSnapshot = it.id
        }
        val records = store.boxFor(UniversalRecord::class.java)
        if (initialized) {
            records.streamById(UniversalRecord_.changeId, { it.changeId }, lastChange, ::update)
        } else {
            records.streamById(UniversalRecord_.id, { it.id }, consumer = ::update)
            initialized = true
        }
        // Do not share mutable aggregate maps with previously published UI states.
        val total = DualStatsAccumulator(weeks, zone, weekStart)
        captures.mergeInto(total)
        val iterator = legacy.values.iterator()
        while (iterator.hasNext()) {
            val (identity, entry) = iterator.next()
            if (captures.covers(identity)) iterator.remove()
            else total.addPrecounted(entry.platform, entry.recordType, entry.sourceApp,
                entry.captureTime, entry.wordCount, entry.primary)
        }
        return total.build()
    }

    private fun update(record: UniversalRecord) {
        lastRecord = maxOf(lastRecord, record.id)
        lastChange = maxOf(lastChange, record.changeId)
        val identity = record.identity
        legacy.remove(record.id)
        if (captures.covers(identity) || com.melonhu.indexrecord.data.model.isAuxiliaryNoSnapshot(record)) return
        legacy[record.id] = identity to SnapshotStatsEntry(
            record.platform, record.recordType, record.sourceApp, record.captureTime,
            WordCountUtils.countWords(record.title, record.content),
            com.melonhu.indexrecord.presentation.RecordContentPolicy.isPrimaryContent(record)
        )
    }
}

private class HistoricalStatsBuilder(weeks: Int, zone: ZoneId, weekStart: StatsWeekStart) {
    private val accumulator = DualStatsAccumulator(weeks = weeks, zone = zone, weekStart = weekStart)
    private val coveredByPlatform = HashMap<String, HashSet<String>>()
    private val platformCache = HashMap<String, String>()

    private fun canonicalPlatform(platform: String): String =
        platformCache.getOrPut(platform) { platform }

    fun addSnapshot(snapshot: RecordSnapshot) {
        val entry = decodeSnapshotStatsEntry(snapshot.recordJson) ?: return
        val platform = canonicalPlatform(snapshot.platform)
        coveredByPlatform.getOrPut(platform) { HashSet() }.add(snapshot.identityId)
        accumulator.addPrecounted(
            platform = entry.platform,
            recordType = entry.recordType,
            sourceApp = entry.sourceApp,
            captureTime = entry.captureTime,
            primary = entry.primary,
            wordCount = entry.wordCount
        )
    }

    fun addLegacyIndexIfUncovered(record: UniversalRecord) {
        val contentId = record.identity.contentId
        if (coveredByPlatform[record.platform]?.contains(contentId) == true) return
        if (com.melonhu.indexrecord.data.model.isAuxiliaryNoSnapshot(record)) return
        accumulator.add(record)
    }

    fun mergeInto(target: DualStatsAccumulator) = target.merge(accumulator)

    fun covers(identity: RecordIdentity) = coveredByPlatform[identity.platform]?.contains(identity.contentId) == true

    fun build(): ComputedStatsBundle = accumulator.build()
}

internal fun computeHistoricalStatsBundle(
    snapshots: Sequence<RecordSnapshot>,
    indexes: Sequence<UniversalRecord>,
    zone: ZoneId = ZoneId.systemDefault(),
    weeks: Int = 52,
    weekStart: StatsWeekStart = StatsWeekStart.SUNDAY
): ComputedStatsBundle {
    val builder = HistoricalStatsBuilder(weeks = weeks, zone = zone, weekStart = weekStart)
    snapshots.forEach(builder::addSnapshot)
    indexes.forEach(builder::addLegacyIndexIfUncovered)
    return builder.build()
}

private fun historyEntries(snapshots: List<RecordSnapshot>, indexes: List<UniversalRecord>): List<HistoricalRecord> {
    val validSnapshots = ArrayList<Pair<RecordSnapshot, UniversalRecord>>(snapshots.size)
    val covered = HashSet<RecordIdentity>()
    for (snapshot in snapshots) {
        val record = snapshot.toRecord()
        if (!com.melonhu.indexrecord.data.model.isAuxiliaryNoSnapshot(record)) {
            validSnapshots.add(snapshot to record)
            covered.add(RecordIdentity(snapshot.platform, snapshot.identityId))
        }
    }
    val entries = ArrayList<HistoricalRecord>(validSnapshots.size)
    for ((snapshot, record) in validSnapshots) {
        entries.add(HistoricalRecord(snapshot.key, record.toDetailRecord(), snapshot.legacy))
    }
    for (index in indexes) {
        if (index.identity !in covered && !com.melonhu.indexrecord.data.model.isAuxiliaryNoSnapshot(index)) {
            entries.add(HistoricalRecord(legacySnapshotKey(index), index.toDetailRecord(), true))
        }
    }
    return entries
}
