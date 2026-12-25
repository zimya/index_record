package com.melonhu.indexrecord.search

/**
 * Serialize mutations spanning SQLite and USearch, including ingestion and resets.
 * SQL commits the results and their replay data together. Only acknowledge that data
 * after a successful snapshot rename. Readers still use the live in-memory index.
 */
internal class SearchVectorWriter(
    private val fts: SearchFtsStore,
    private val vectors: VectorIndexStore
) {
    private var pending = 0
    private var hasDelta = false
    private var needsReplay = true

    init {
        replayIfNeeded()
    }

    private fun replayIfNeeded() {
        if (!needsReplay) return
        val changes = fts.pendingVectorChanges()
        pending = vectors.applyChanges(changes)
        hasDelta = changes.isNotEmpty()
        needsReplay = false
    }

    @Synchronized
    private fun update(allowCheckpoint: Boolean = true, commit: () -> List<VectorChange>) {
        replayIfNeeded()
        val changes = commit()
        if (changes.isEmpty()) return
        hasDelta = true
        needsReplay = true
        pending += vectors.applyChanges(changes)
        needsReplay = false
        if (allowCheckpoint && pending >= CHECKPOINT_CHANGES) flush()
    }

    fun upsertRecords(records: List<RecordTextInput>) = update(allowCheckpoint = false) {
        fts.upsertRecordsLight(records).map { VectorChange(it, null) }
    }

    fun writeText(results: List<TextIndexResult>) = update { fts.commitTextVectors(results) }

    fun writeImage(id: Long, vector: FloatArray?) = update { fts.commitImageVector(id, vector) }

    @Synchronized
    fun flush() {
        replayIfNeeded()
        if (pending == 0 && !hasDelta) return
        vectors.flushIfDirty()
        fts.clearVectorChanges()
        pending = 0
        hasDelta = false
    }

    @Synchronized
    fun clear() {
        fts.clearAll()
        vectors.clear()
        pending = 0
        hasDelta = false
        needsReplay = false
    }

    private companion object {
        const val CHECKPOINT_CHANGES = 2048
    }
}
