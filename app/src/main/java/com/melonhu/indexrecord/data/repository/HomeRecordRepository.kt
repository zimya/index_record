package com.melonhu.indexrecord.data.repository

import io.objectbox.BoxStore
import io.objectbox.query.Query
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import io.objectbox.query.QueryCondition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.presentation.HomeRecordPage
import com.melonhu.indexrecord.presentation.HomeRecordSummary
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.toHomeRecordSummary
import java.util.concurrent.Callable

internal const val HOME_PAGE_SIZE = 60
private const val HOME_MAX_FETCH_BATCH = 120

class HomeRecordRepository(private val store: BoxStore = ObjectBox.store) {
    private val recordBox = store.boxFor(UniversalRecord::class.java)
    private val rawBox = store.boxFor(RawData::class.java)

    fun observeRecordChanges(): Flow<Unit> = callbackFlow {
        val subscription = store.subscribe(UniversalRecord::class.java).onlyChanges().observer {
            trySend(Unit)
        }
        awaitClose { subscription.cancel() }
    }.conflate()

    internal fun loadPage(
        filter: HomeQueryFilter,
        startRawOffset: Long = 0L,
        pageSize: Int = HOME_PAGE_SIZE
    ): HomeRecordPage = store.callInReadTx(Callable {
        val query = buildHomeQuery(filter)
            ?: return@Callable HomeRecordPage(emptyList(), 0L, false)
        try {
            val targetCount = pageSize.coerceAtLeast(1)
            val batchCap = targetCount.coerceIn(1, HOME_MAX_FETCH_BATCH).toLong()
            val items = ArrayList<HomeRecordSummary>(minOf(targetCount, HOME_MAX_FETCH_BATCH))
            var rawOffset = startRawOffset.coerceAtLeast(0L)
            var hasMore = false
            val includeSecondary = filter.isActive

            while (true) {
                val remaining = (targetCount - items.size).toLong()
                // Probe one row past targetCount so we know hasMore without running query.count().
                val fetchLimit = minOf(remaining + 1L, batchCap + 1L)
                val batch = query.find(rawOffset, fetchLimit)
                if (batch.isEmpty()) break
                var consumed = 0L
                for (record in batch) {
                    if (!includeSecondary && !RecordContentPolicy.isPrimaryContent(record)) {
                        consumed++
                        continue
                    }
                    if (items.size >= targetCount) {
                        hasMore = true
                        break
                    }
                    items.add(toHomeRecordSummary(record))
                    consumed++
                }
                rawOffset += consumed
                if (hasMore || batch.size < fetchLimit) break
            }
            HomeRecordPage(
                items = items,
                nextRawOffset = rawOffset,
                hasMore = hasMore
            )
        } finally {
            query.close()
        }
    })

    fun getRecordById(id: Long): UniversalRecord? = if (id > 0L) recordBox.get(id) else null

    private fun buildHomeQuery(filter: HomeQueryFilter): Query<UniversalRecord>? {
        var condition: QueryCondition<UniversalRecord>? = null
        fun andCondition(next: QueryCondition<UniversalRecord>) {
            condition = condition?.and(next) ?: next
        }

        filter.startMillis?.let { andCondition(UniversalRecord_.captureTime.greaterOrEqual(it)) }
        filter.endMillis?.let { andCondition(UniversalRecord_.captureTime.lessOrEqual(it)) }

        if (filter.isActive) {
            if (filter.platforms.isNotEmpty()) {
                val platforms = filter.platforms.toTypedArray()
                andCondition(
                    if (platforms.size == 1) {
                        UniversalRecord_.platform.equal(platforms[0], CASE_SENSITIVE)
                    } else {
                        UniversalRecord_.platform.oneOf(platforms, CASE_SENSITIVE)
                    }
                )
            }
            if (filter.types.isNotEmpty()) {
                val grouped = filter.types
                    .filter { ':' in it }
                    .groupBy({ it.substringBefore(':') }, { it.substringAfter(':') })
                if (grouped.isEmpty()) return null
                var typeClause: QueryCondition<UniversalRecord>? = null
                for ((platform, types) in grouped) {
                    val typeMatch = if (types.size == 1) {
                        UniversalRecord_.recordType.equal(types[0], CASE_SENSITIVE)
                    } else {
                        UniversalRecord_.recordType.oneOf(types.toTypedArray(), CASE_SENSITIVE)
                    }
                    val pair = UniversalRecord_.platform.equal(platform, CASE_SENSITIVE).and(typeMatch)
                    typeClause = typeClause?.or(pair) ?: pair
                }
                typeClause?.let(::andCondition)
            }
        } else {
            excludeKnownSecondaryCondition(RecordContentPolicy.secondaryPlatformsByType())
                ?.let(::andCondition)
        }

        val builder = if (condition != null) recordBox.query(condition) else recordBox.query()
        return builder.orderDesc(UniversalRecord_.captureTime).build()
    }

    private fun excludeKnownSecondaryCondition(
        secondaryByType: Map<String, Set<String>>
    ): QueryCondition<UniversalRecord>? {
        var combined: QueryCondition<UniversalRecord>? = null
        for ((type, platforms) in secondaryByType) {
            if (platforms.isEmpty()) continue
            var platformExcluded: QueryCondition<UniversalRecord>? = null
            for (platform in platforms) {
                val neq = UniversalRecord_.platform.notEqual(platform, CASE_SENSITIVE)
                platformExcluded = platformExcluded?.and(neq) ?: neq
            }
            val typeNotEqual = UniversalRecord_.recordType.notEqual(type, CASE_SENSITIVE)
            val clause = if (platformExcluded != null) typeNotEqual.or(platformExcluded) else typeNotEqual
            combined = combined?.and(clause) ?: clause
        }
        return combined
    }

    // Filter options project only indexed identity fields, not large content/metadata strings.
    private fun <T> observeOptions(snapshot: () -> T): Flow<T> = observeRecordSnapshots(store, snapshot)
        .map { it.getOrThrow() }

    val availablePlatforms: Flow<List<String>> = observeOptions {
        val query = recordBox.query().build()
        try {
            query.property(UniversalRecord_.platform).distinct().findStrings().orEmpty()
                .filter { !it.isNullOrBlank() }
                .distinct()
                .sorted()
        } finally {
            query.close()
        }
    }

    val availableTypes: Flow<List<String>> = observeOptions {
        val query = recordBox.query().build()
        val platforms = try {
            query.property(UniversalRecord_.platform).distinct().findStrings().orEmpty()
        } finally {
            query.close()
        }
        platforms.flatMap { platform ->
            val typesQuery = recordBox.query(UniversalRecord_.platform.equal(platform)).build()
            try {
                typesQuery.property(UniversalRecord_.recordType).distinct().findStrings().orEmpty()
                    .filter { !it.isNullOrBlank() }
                    .map { RecordContentPolicy.filterTypeKey(platform, it) }
            } finally {
                typesQuery.close()
            }
        }.distinct().sortedBy(RecordContentPolicy::filterTypeLabel)
    }

    private fun activeRawPendingCount(): Long {
        val query = rawBox.query(RawData_.isParsed.equal(false)).build()
        return try {
            query.count()
        } finally {
            query.close()
        }
    }

    val rawPendingCount: Flow<Long> = callbackFlow {
        val subscription = store.subscribe(RawData::class.java).onlyChanges().observer {
            trySend(activeRawPendingCount())
        }
        trySend(activeRawPendingCount())
        awaitClose { subscription.cancel() }
    }.conflate().flowOn(Dispatchers.IO)
}
