package com.melonhu.indexrecord.data.repository

import io.objectbox.BoxStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.presentation.HomeQueryPolicy
import com.melonhu.indexrecord.presentation.RecordContentPolicy

class HomeRecordRepository(private val store: BoxStore = ObjectBox.store) {
    private val recordBox = store.boxFor(UniversalRecord::class.java)
    private val rawBox = store.boxFor(RawData::class.java)

    internal data class Page(val records: List<UniversalRecord>, val more: Boolean)

    internal fun page(filter: HomeQueryFilter, limit: Int): Flow<Page> =
        observeRecordSnapshots(store) { readPage(filter, limit) }.mapNotNull { it.getOrNull() }

    internal fun readPage(filter: HomeQueryFilter, limit: Int): Page {
        require(limit > 0)
        val exact = io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
        val rows = ArrayList<UniversalRecord>()
        var cursorTime: Long? = null
        var cursorId: Long? = null
        val typeFilter = if (filter.types.isNotEmpty() && filter.types.all { ':' in it }) {
            filter.types.map { it.substringAfter(':') }.distinct().toTypedArray()
        } else null
        while (true) {
            val builder = recordBox.query()
            filter.startMillis?.let { builder.greaterOrEqual(UniversalRecord_.captureTime, it) }
            filter.endMillis?.let { builder.lessOrEqual(UniversalRecord_.captureTime, it) }
            if (filter.platforms.isNotEmpty()) builder.`in`(UniversalRecord_.platform, filter.platforms.toTypedArray(), exact)
            if (typeFilter != null) builder.`in`(UniversalRecord_.recordType, typeFilter, exact)
            val ct = cursorTime
            val cid = cursorId
            val batch = if (ct != null && cid != null) {
                val cursorCond = UniversalRecord_.captureTime.less(ct)
                    .or(UniversalRecord_.captureTime.equal(ct).and(UniversalRecord_.id.less(cid)))
                builder.build().close()
                var baseCond: io.objectbox.query.QueryCondition<UniversalRecord> = cursorCond
                filter.startMillis?.let { baseCond = baseCond.and(UniversalRecord_.captureTime.greaterOrEqual(it)) }
                filter.endMillis?.let { baseCond = baseCond.and(UniversalRecord_.captureTime.lessOrEqual(it)) }
                if (filter.platforms.isNotEmpty()) {
                    baseCond = baseCond.and(UniversalRecord_.platform.oneOf(filter.platforms.toTypedArray(), exact))
                }
                if (typeFilter != null) {
                    baseCond = baseCond.and(UniversalRecord_.recordType.oneOf(typeFilter, exact))
                }
                recordBox.query(baseCond)
                    .orderDesc(UniversalRecord_.captureTime)
                    .orderDesc(UniversalRecord_.id)
                    .build().use { it.find(0L, 256L) }
            } else {
                builder.orderDesc(UniversalRecord_.captureTime).orderDesc(UniversalRecord_.id).build().use {
                    it.find(0L, 256L)
                }
            }
            for (row in HomeQueryPolicy.apply(batch, filter)) {
                if (rows.size == limit) return Page(rows, true)
                rows.add(row)
            }
            if (batch.size < 256) break
            val last = batch.last()
            cursorTime = last.captureTime
            cursorId = last.id
        }
        return Page(rows, false)
    }

    // Filter options project only indexed identity fields, not large content/metadata strings.
    private fun <T> observeOptions(snapshot: () -> T): Flow<T> = observeRecordSnapshots(store, snapshot)
        .mapNotNull { it.getOrNull() }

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
        val exact = io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
        val query = recordBox.query().build()
        val platforms = try {
            query.property(UniversalRecord_.platform).distinct().findStrings().orEmpty()
                .filter { !it.isNullOrBlank() }
        } finally {
            query.close()
        }
        platforms.flatMap { platform ->
            val typesQuery = recordBox.query(UniversalRecord_.platform.equal(platform, exact)).build()
            try {
                typesQuery.property(UniversalRecord_.recordType).distinct().findStrings().orEmpty()
                    .filter { !it.isNullOrBlank() }
                    .map { RecordContentPolicy.filterTypeKey(platform, it) }
            } finally {
                typesQuery.close()
            }
        }.distinct().sortedBy(RecordContentPolicy::filterTypeLabel)
    }

    internal data class Pending(val count: Long, val throughId: Long)
    internal val rawPending: Flow<Pending> = callbackFlow {
        val subscription = store.subscribe(RawData::class.java).onlyChanges().observer { trySend(Unit) }
        trySend(Unit)
        awaitClose { subscription.cancel() }
    }.conflate().map {
        store.callInReadTx(java.util.concurrent.Callable {
            rawBox.query(RawData_.isParsed.equal(false)).orderDesc(RawData_.id).build().use {
                Pending(it.count(), it.findFirst()?.id ?: 0L)
            }
        })
    }.flowOn(Dispatchers.IO)

    val rawPendingCount: Flow<Long> = rawPending.map { it.count }

}
