package com.melonhu.indexrecord.logic

import android.content.Context
import android.util.Log
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.data.model.UniversalRecord
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.reactive.DataSubscription
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Use the last ID displayed to the user, even if another capture has arrived meanwhile. */
internal fun clearConfirmedRaw(store: BoxStore, throughId: Long): Long = store.callInTx(java.util.concurrent.Callable {
    store.boxFor(RawData::class.java).query(RawData_.id.lessOrEqual(throughId)).build().use { it.remove() }
})

object DataProcessor {

    private const val TAG = "DataProcessor"
    private const val CHUNK_SIZE = 25L

    data class SyncProgress(
        val isRunning: Boolean,
        val total: Int,
        val processed: Int
    )

    private val _syncProgress = MutableStateFlow(SyncProgress(isRunning = false, total = 0, processed = 0))
    val syncProgress: StateFlow<SyncProgress> = _syncProgress

    private val persistenceContext = RecordPersistenceContext()
    private val processingRequests = Channel<Unit>(Channel.CONFLATED)
    private val processingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val subscriptionLock = Any()
    private var observedStore: BoxStore? = null
    private var rawSubscription: DataSubscription? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastObservedMaxRawId: Long = 0L
    @Volatile
    private var lastCompletedScanMaxId: Long = 0L
    @Volatile
    private var databaseGeneration: Long = 0L
    private val pendingRetryRetained = AtomicBoolean(false)

    fun onDatabaseCleared() {
        databaseGeneration++
        lastObservedMaxRawId = 0L
        lastCompletedScanMaxId = 0L
        pendingRetryRetained.set(false)
        persistenceContext.clearCaches()
    }

    init {
        processingScope.launch {
            for (request in processingRequests) {
                val retryRetained = pendingRetryRetained.getAndSet(false)
                try {
                    processPendingData(retryRetained = retryRetained)
                } catch (e: Exception) {
                    Log.e(TAG, "Raw data retained after processing failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun start(store: BoxStore = ObjectBox.store, context: Context? = null) {
        if (context != null) appContext = context.applicationContext
        synchronized(subscriptionLock) {
            if (observedStore === store && rawSubscription != null) return
            rawSubscription?.cancel()
            observedStore = store
            lastObservedMaxRawId = 0L
            lastCompletedScanMaxId = 0L
            rawSubscription = store.subscribe(RawData::class.java).observer {
                onRawDataChanged(store)
            }
        }
        onRawDataChanged(store)
    }

    private fun onRawDataChanged(store: BoxStore) {
        val rawBox = store.boxFor(RawData::class.java)
        val maxId = latestActiveRawId(rawBox)
        if (maxId == 0L) {
            lastObservedMaxRawId = 0L
            lastCompletedScanMaxId = 0L
            return
        }
        if (maxId > lastObservedMaxRawId) {
            lastObservedMaxRawId = maxId
            requestProcessing(retryRetained = false)
        }
    }

    private fun latestActiveRawId(rawBox: Box<RawData>): Long {
        val query = rawBox.query(RawData_.isParsed.equal(false)).orderDesc(RawData_.id).build()
        return try {
            query.findFirst()?.id ?: 0L
        } finally {
            query.close()
        }
    }

    fun requestProcessing(retryRetained: Boolean = true) {
        if (retryRetained) pendingRetryRetained.set(true)
        processingRequests.trySend(Unit)
    }

    @Synchronized
    fun dismissPendingRawData(throughId: Long): Long {
        val rawBox = ObjectBox.store.boxFor(RawData::class.java)
        var count = 0L
        ObjectBox.store.runInTx {
            rawBox.query(RawData_.isParsed.equal(false).and(RawData_.id.lessOrEqual(throughId))).build().use { query ->
                while (true) {
                    val items = query.find(0, CHUNK_SIZE)
                    if (items.isEmpty()) break
                    items.forEach { it.isParsed = true }
                    rawBox.put(items)
                    count += items.size
                }
            }
        }
        lastObservedMaxRawId = 0L
        lastCompletedScanMaxId = 0L
        pendingRetryRetained.set(false)
        _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
        return count
    }

    @Synchronized
    fun clearFailedRawData(throughId: Long): Long {
        val count = clearConfirmedRaw(ObjectBox.store, throughId)
        lastObservedMaxRawId = 0L
        lastCompletedScanMaxId = 0L
        pendingRetryRetained.set(false)
        _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
        return count
    }

    @Synchronized
    fun processPendingData() = processPendingData(retryRetained = true)

    @Synchronized
    fun processPendingData(retryRetained: Boolean) {
        val rawBox = ObjectBox.store.boxFor(RawData::class.java)
        com.melonhu.indexrecord.plugin.PluginDiscoveryManager.awaitDiscovery()
        val recordBox = ObjectBox.store.boxFor(UniversalRecord::class.java)

        val queryBuilder = rawBox.query(
            if (retryRetained || lastCompletedScanMaxId == 0L) {
                RawData_.isParsed.equal(false)
            } else {
                RawData_.isParsed.equal(false).and(RawData_.id.greater(lastCompletedScanMaxId))
            }
        ).order(RawData_.id)
        val query = queryBuilder.build()
        var retainedOffset = 0L
        var processed = 0
        try {
            val initialCount = query.count().toInt()
            if (initialCount == 0) {
                if (latestActiveRawId(rawBox) == 0L) {
                    lastObservedMaxRawId = 0L
                    lastCompletedScanMaxId = 0L
                }
                _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
                return
            }

            Log.i(TAG, "Found $initialCount raw records. Starting plugin chunked process (retryRetained=$retryRetained)...")

            var total = initialCount
            _syncProgress.value = SyncProgress(isRunning = true, total = total, processed = 0)

            val processing = CaptureProcessing(contextProvider = { appContext })
            val recordRepository = ObjectBoxRecordRepository(recordBox)
            val persistence = RecordPersistence(recordRepository, persistenceContext)

            while (true) {
                val startGen = databaseGeneration
                val chunk = query.find(retainedOffset, CHUNK_SIZE)
                if (chunk.isEmpty()) break

                val chunkMaxId = chunk.maxOf { it.id }
                if (chunkMaxId > lastObservedMaxRawId) lastObservedMaxRawId = chunkMaxId

                val parsedItems = processing.parseChunk(chunk, persistence) { raw, e ->
                    Log.e(TAG, "Failed to process raw ID ${raw.id} (${e.javaClass.simpleName})")
                }
                if (databaseGeneration != startGen) {
                    Log.i(TAG, "Database cleared during parseChunk; aborting stale persist")
                    break
                }
                chunk.zip(parsedItems).forEach { (raw, capture) ->
                    raw.recordDiagnostic(capture)
                }

                var committed = false
                ObjectBox.store.runInTx {
                    if (databaseGeneration != startGen) return@runInTx
                    val processedRawIds = processing.persist(parsedItems, persistence)
                    if (processedRawIds.isNotEmpty()) rawBox.remove(*processedRawIds)
                    committed = true
                }
                if (!committed) break
                // Advance scan watermark ONLY after the transaction has durably committed.
                if (chunkMaxId > lastCompletedScanMaxId) lastCompletedScanMaxId = chunkMaxId
                val persisted = recordRepository.drainPersisted()
                RecordStorageEvents.notifyRecordsPersisted(persisted)
                persisted.groupBy { it.platform }.forEach { (platform, records) ->
                    DiagnosticsRecorder.recordWritten(platform, records.size)
                }
                retainedOffset += parsedItems.count { !it.result.consumeRaw }
                parsedItems.filter { !it.result.consumeRaw }.forEach { item ->
                    val raw = chunk.firstOrNull { it.id == item.rawId }
                    Log.w(TAG, "Retained raw ID ${item.rawId} (${item.result.javaClass.simpleName}) " +
                        com.melonhu.indexrecord.diagnostics.DiagnosticsRedaction.url(raw?.url.orEmpty()))
                }

                processed += chunk.size
                total = maxOf(total, processed + query.count().toInt() - retainedOffset.toInt())
                _syncProgress.value = SyncProgress(isRunning = true, total = total, processed = processed.coerceAtMost(total))
            }
        } finally {
            query.close()
            _syncProgress.value = SyncProgress(isRunning = false, total = 0, processed = 0)
        }
        Log.i(TAG, "Completed processing raw data. Processed count: $processed")
    }
}
