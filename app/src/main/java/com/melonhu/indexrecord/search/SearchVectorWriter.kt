package com.melonhu.indexrecord.search

import java.io.File

/**
 * Serialize mutations spanning SQLite and USearch. Each snapshot acknowledges only
 * its own SQL journal. A single capture can invalidate keys in both indexes.
 */
internal class SearchVectorWriter(
    private val fts: SearchFtsStore,
    private val quality: VectorIndexStore,
    private val fastFile: File
) {
    // BGE normalizes every document and query once. Use a dot product in the graph,
    // as in the native filtered scan, instead of recomputing both norms at every edge.
    private val fast = lazy {
        VectorIndexStore(fastFile, TextIndexMode.FAST.dimensions, expansionAdd = 64L, metric = "ip")
    }
    private val pending = IntArray(TextIndexMode.entries.size)
    private val hasDelta = BooleanArray(TextIndexMode.entries.size)
    private var needsReplay = true

    init {
        if (UsearchNative.available) restore()
    }

    private fun restore() {
        replayIfNeeded()
        for (mode in TextIndexMode.entries) {
            if (mode.isFast && !fastFile.exists() && !fast.isInitialized() &&
                fts.getIndexingCounts(mode).doneText == 0 && !fts.hasFastVectors()) continue
            val index = store(mode)
            if (!fts.verifySnapshot(mode, index)) {
                index.clear()
                pending[mode.ordinal] = 0
                hasDelta[mode.ordinal] = false
            }
        }
    }

    fun store(mode: TextIndexMode) = if (mode.isFast) fast.value else quality

    private fun replayIfNeeded() {
        if (!UsearchNative.available || !needsReplay) return
        for (mode in TextIndexMode.entries) {
            val changes = fts.pendingVectorChanges(mode)
            pending[mode.ordinal] = if (changes.isNotEmpty()) store(mode).applyChanges(changes) else 0
            hasDelta[mode.ordinal] = changes.isNotEmpty()
        }
        needsReplay = false
    }

    @Synchronized
    private fun update(allowCheckpoint: Boolean = true, commit: () -> List<VectorChange>) {
        replayIfNeeded()
        val changes = commit()
        if (!UsearchNative.available || changes.isEmpty()) return
        needsReplay = true
        for ((mode, batch) in changes.groupBy { it.mode }) {
            hasDelta[mode.ordinal] = true
            pending[mode.ordinal] += store(mode).applyChanges(batch)
        }
        needsReplay = false
        if (allowCheckpoint) {
            for (mode in TextIndexMode.entries) {
                if (pending[mode.ordinal] >= CHECKPOINT_CHANGES) checkpoint(mode)
            }
        }
    }

    fun upsertRecords(records: List<RecordTextInput>) = update(allowCheckpoint = false) {
        fts.upsertRecordsLight(records)
    }

    fun migrateLegacyRecords(ids: List<Long>) = update {
        fts.resetRecordsToPendingForChunking(ids)
    }

    fun writeText(results: List<TextIndexResult>, mode: TextIndexMode) = update {
        fts.commitTextVectors(results, mode)
    }

    fun writeImage(id: Long, vector: FloatArray?) = update { fts.commitImageVector(id, vector) }

    private fun checkpoint(mode: TextIndexMode) {
        if (!UsearchNative.available || (pending[mode.ordinal] == 0 && !hasDelta[mode.ordinal])) return
        val index = store(mode)
        index.flushIfDirty()
        fts.acknowledgeSnapshot(mode, index.snapshotSignature(mode))
        pending[mode.ordinal] = 0
        hasDelta[mode.ordinal] = false
    }

    @Synchronized
    fun flush() {
        replayIfNeeded()
        TextIndexMode.entries.forEach(::checkpoint)
    }

    @Synchronized
    fun clear() {
        fts.clearAll()
        quality.clear()
        if (fast.isInitialized() || fastFile.exists()) fast.value.clear()
        pending.fill(0)
        hasDelta.fill(false)
        needsReplay = false
    }

    private companion object {
        const val CHECKPOINT_CHANGES = 2048
    }
}
