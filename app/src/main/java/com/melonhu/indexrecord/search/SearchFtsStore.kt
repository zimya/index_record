package com.melonhu.indexrecord.search

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

internal object IndexStatus {
    const val PENDING = 0
    const val DONE = 1
    const val FAILED = 2
}

internal data class FtsHit(
    val recordId: Long,
    val bm25Score: Double
)

internal data class MatchedOcrImage(
    val imageId: Long = 0L,
    val imageUrl: String,
    val ocrText: String
)

internal data class OcrFtsHit(
    val recordId: Long,
    val bm25Score: Double,
    val matchedImages: List<MatchedOcrImage> = emptyList()
) {
    constructor(recordId: Long, bm25Score: Double, ocrText: String, imageUrl: String) : this(
        recordId = recordId,
        bm25Score = bm25Score,
        matchedImages = if (imageUrl.isNotBlank() || ocrText.isNotBlank()) {
            listOf(MatchedOcrImage(0L, imageUrl, ocrText))
        } else emptyList()
    )

    val ocrText: String get() = matchedImages.firstOrNull()?.ocrText.orEmpty()
    val imageUrl: String get() = matchedImages.firstOrNull()?.imageUrl.orEmpty()
}

internal data class PendingImageTask(
    val imageId: Long,
    val recordId: Long,
    val imageUrl: String,
    val downloadStatus: Int,
    val ocrStatus: Int,
    val vecStatus: Int
)

internal data class IndexedImageInfo(
    val imageId: Long,
    val recordId: Long,
    val imageUrl: String,
    val ocrText: String
)

internal data class PendingTextChunk(
    val chunkId: Long,
    val recordId: Long,
    val chunkIndex: Int,
    val charStart: Int,
    val charEnd: Int,
    val vecStatus: Int
)

internal data class TextChunkInfo(
    val chunkId: Long,
    val recordId: Long,
    val chunkIndex: Int,
    val charStart: Int,
    val charEnd: Int
)

internal data class IndexingCounts(
    val pendingText: Int,
    val doneText: Int,
    val failedText: Int,
    val pendingDownload: Int,
    val doneDownload: Int,
    val failedDownload: Int,
    val pendingOcr: Int,
    val doneOcr: Int,
    val pendingImages: Int,
    val failedImages: Int,
    val pendingImageVec: Int,
    val doneImageVec: Int,
    val failedImageVec: Int
) {
    val totalText: Int get() = pendingText + doneText + failedText
    val totalImages: Int get() = pendingDownload + doneDownload + failedDownload
    val totalPending: Int get() = pendingText + pendingImages + pendingImageVec
}

internal data class RecordTextInput(
    val recordId: Long,
    val title: String,
    val author: String,
    val bodyText: String,
    val imageUrls: List<String>,
    val captureTime: Long = 0L,
    val platform: String = "",
    val recordType: String = "",
    val sourceApp: String = ""
)

internal data class RecordMetadataUpdate(
    val recordId: Long,
    val captureTime: Long,
    val platform: String,
    val recordType: String,
    val sourceApp: String
)

internal class SearchFtsStore(
    dbPath: String,
    driver: SQLiteDriver = BundledSQLiteDriver()
) : AutoCloseable {

    private val lock = Any()
    private val connection: SQLiteConnection
    private val statements = HashMap<String, SQLiteStatement>()

    // Only for fixed indexing SQL, under lock. Never cache user queries or variable IN lists.
    // Reset before COMMIT so RETURNING statements do not keep the transaction open.
    private inline fun <T> withStatement(sql: String, block: (SQLiteStatement) -> T): T {
        val stmt = statements.getOrPut(sql) { connection.prepare(sql) }
        return try {
            block(stmt)
        } finally {
            stmt.reset()
            stmt.clearBindings()
        }
    }

    init {
        if (dbPath != ":memory:") {
            File(dbPath).parentFile?.mkdirs()
        }
        connection = driver.open(dbPath)
        initSchema()
    }

    private fun initSchema() = synchronized(lock) {
        connection.exec("PRAGMA journal_mode=WAL;")
        connection.exec("PRAGMA synchronous=NORMAL;")
        connection.exec("PRAGMA busy_timeout=5000;")

        connection.exec(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS records_fts USING fts5(
                title_tokens,
                author_tokens,
                body_tokens,
                ocr_tokens,
                tokenize='unicode61'
            );
            """.trimIndent()
        )
        connection.exec(
            """
            CREATE TABLE IF NOT EXISTS record_index_state (
                record_id INTEGER PRIMARY KEY,
                text_hash TEXT NOT NULL,
                text_vec_status INTEGER NOT NULL DEFAULT 0,
                bge_vec_status INTEGER NOT NULL DEFAULT 0,
                capture_time INTEGER NOT NULL DEFAULT 0,
                platform TEXT NOT NULL DEFAULT '',
                record_type TEXT NOT NULL DEFAULT '',
                source_app TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            );
            """.trimIndent()
        )
        connection.exec(
            """
            CREATE TABLE IF NOT EXISTS image_index_state (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                record_id INTEGER NOT NULL,
                image_url TEXT NOT NULL,
                ocr_text TEXT NOT NULL DEFAULT '',
                download_status INTEGER NOT NULL DEFAULT 0,
                ocr_status INTEGER NOT NULL DEFAULT 0,
                vec_status INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                UNIQUE(record_id, image_url)
            );
            """.trimIndent()
        )

        for (mode in TextIndexMode.entries) {
            connection.exec(
                """
                CREATE TABLE IF NOT EXISTS ${mode.chunks} (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    record_id INTEGER NOT NULL,
                    chunk_index INTEGER NOT NULL,
                    char_start INTEGER NOT NULL,
                    char_end INTEGER NOT NULL,
                    vec_status INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(record_id, chunk_index)
                );
                """.trimIndent()
            )
            connection.exec("CREATE TABLE IF NOT EXISTS ${mode.journal} (vector_key INTEGER PRIMARY KEY, payload BLOB);")
        }
        connection.exec(
            """
            CREATE TABLE IF NOT EXISTS index_meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            """.trimIndent()
        )

        ensureRecordMetadataColumns()
        ensureDownloadStatusColumn()

        connection.exec("CREATE INDEX IF NOT EXISTS idx_record_vec_status ON record_index_state(text_vec_status);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_record_meta_time ON record_index_state(capture_time);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_record_meta_app ON record_index_state(source_app, platform, record_type);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_image_record_id ON image_index_state(record_id);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_image_download_ocr ON image_index_state(download_status, ocr_status);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_image_vec ON image_index_state(vec_status, download_status);")
        connection.exec(
            "CREATE INDEX IF NOT EXISTS idx_pending_image ON image_index_state(record_id DESC, id ASC) " +
                "WHERE download_status = 0 OR (download_status = 1 AND ocr_status = 0);"
        )
        connection.exec(
            "CREATE INDEX IF NOT EXISTS idx_ready_image ON image_index_state(record_id DESC, id ASC) " +
                "WHERE vec_status = 0 AND download_status = 1;"
        )
        connection.exec("CREATE INDEX IF NOT EXISTS idx_text_chunk_record_id ON text_chunk_index_state(record_id);")
        connection.exec("CREATE INDEX IF NOT EXISTS idx_text_chunk_vec_status ON text_chunk_index_state(vec_status, record_id);")

        connection.exec("CREATE INDEX IF NOT EXISTS idx_bge_pending ON record_index_state(record_id) WHERE bge_vec_status = 0;")
        connection.exec("DROP INDEX IF EXISTS idx_bge_done;")
        initTextChunkMigrationFlagIfFresh()
        initProgressCounts()
    }

    private fun initTextChunkMigrationFlagIfFresh() {
        val current = queryMeta(META_TEXT_CHUNK_MIGRATION)
        if (current != null) return
        val hasLegacyDone = connection.prepare(
            "SELECT EXISTS(SELECT 1 FROM record_index_state WHERE text_vec_status = ${IndexStatus.DONE})"
        ).use { stmt ->
            stmt.step() && stmt.getLong(0) != 0L
        }
        if (!hasLegacyDone) {
            setMeta(META_TEXT_CHUNK_MIGRATION, META_DONE)
        }
    }

    private fun queryMeta(key: String): String? =
        connection.prepare("SELECT value FROM index_meta WHERE key = ?").use { stmt ->
            stmt.bindText(1, key)
            if (stmt.step()) stmt.getText(0) else null
        }

    private fun setMeta(key: String, value: String) {
        connection.prepare("INSERT OR REPLACE INTO index_meta(key, value) VALUES (?, ?)").use { stmt ->
            stmt.bindText(1, key)
            stmt.bindText(2, value)
            stmt.step()
        }
    }

    private fun ensureRecordMetadataColumns() {
        val existingCols = HashSet<String>()
        connection.prepare("PRAGMA table_info(record_index_state)").use { stmt ->
            while (stmt.step()) {
                existingCols.add(stmt.getText(1))
            }
        }
        if ("bge_vec_status" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN bge_vec_status INTEGER NOT NULL DEFAULT 0;")
        }
        if ("capture_time" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN capture_time INTEGER NOT NULL DEFAULT 0;")
        }
        if ("platform" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN platform TEXT NOT NULL DEFAULT '';")
        }
        if ("record_type" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN record_type TEXT NOT NULL DEFAULT '';")
        }
        if ("source_app" !in existingCols) {
            connection.exec("ALTER TABLE record_index_state ADD COLUMN source_app TEXT NOT NULL DEFAULT '';")
        }
    }

    private fun ensureDownloadStatusColumn() {
        var hasDownloadStatus = false
        connection.prepare("PRAGMA table_info(image_index_state)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "download_status") {
                    hasDownloadStatus = true
                    break
                }
            }
        }
        if (!hasDownloadStatus) {
            connection.exec(
                "ALTER TABLE image_index_state ADD COLUMN download_status INTEGER NOT NULL DEFAULT 0;"
            )
            connection.exec(
                "UPDATE image_index_state SET download_status = CASE WHEN ocr_status = 1 OR vec_status = 1 THEN 1 WHEN ocr_status = 2 AND vec_status = 2 THEN 2 ELSE 0 END;"
            )
        }
    }

    fun recordIdsNeedingMetadata(limit: Int): List<Long> = synchronized(lock) {
        val ids = ArrayList<Long>(limit)
        connection.prepare(
            "SELECT record_id FROM record_index_state WHERE platform = '' LIMIT ?"
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                ids.add(stmt.getLong(0))
            }
        }
        ids
    }

    fun updateRecordMetadataBatch(updates: List<RecordMetadataUpdate>) {
        if (updates.isEmpty()) return
        synchronized(lock) {
            inTx {
                connection.prepare(
                    """
                    UPDATE record_index_state
                    SET capture_time = ?, platform = ?, record_type = ?, source_app = ?
                    WHERE record_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    for (u in updates) {
                        stmt.reset()
                        stmt.bindLong(1, u.captureTime)
                        stmt.bindText(2, u.platform)
                        stmt.bindText(3, u.recordType)
                        stmt.bindText(4, u.sourceApp)
                        stmt.bindLong(5, u.recordId)
                        stmt.step()
                    }
                }
            }
        }
    }

    fun getAllIndexedRecordIds(): HashSet<Long> = synchronized(lock) {
        val ids = HashSet<Long>()
        connection.prepare("SELECT record_id FROM record_index_state").use { stmt ->
            while (stmt.step()) {
                ids.add(stmt.getLong(0))
            }
        }
        ids
    }

    fun upsertRecordsLight(items: List<RecordTextInput>, now: Long = System.currentTimeMillis()): List<VectorChange> {
        if (items.isEmpty()) return emptyList()
        val removals = ArrayList<VectorChange>()
        synchronized(lock) {
            inTx {
                for (item in items) {
                    upsertSingleInternal(item, now, removals)
                }
                for ((mode, changes) in removals.groupBy { it.mode }) saveDelta(changes, mode)
            }
        }
        return removals
    }

    fun upsertRecordLight(item: RecordTextInput, now: Long = System.currentTimeMillis()): List<Long> =
        upsertRecordsLight(listOf(item), now).filter { !it.mode.isFast }.map { it.key }

    private fun upsertSingleInternal(
        item: RecordTextInput,
        now: Long,
        removals: MutableList<VectorChange>
    ) {
        val hash = sha256("${item.title}\u0000${item.author}\u0000${item.bodyText}")
        val existingHash = querySingleText(
            "SELECT text_hash FROM record_index_state WHERE record_id = ?",
            item.recordId
        )

        if (existingHash != hash) {
            if (existingHash != null) {
                removals.add(VectorChange(VectorIndexStore.textKey(item.recordId), null))
                for (mode in TextIndexMode.entries) {
                    withStatement("DELETE FROM ${mode.chunks} WHERE record_id = ? RETURNING id") { stmt ->
                        stmt.bindLong(1, item.recordId)
                        while (stmt.step()) {
                            removals.add(VectorChange(VectorIndexStore.textChunkKey(stmt.getLong(0)), null, mode))
                        }
                    }
                }
            }

            val titleTokens = SearchTokenizer.tokenizeForIndex(item.title)
            val authorTokens = SearchTokenizer.tokenizeForIndex(item.author)
            val bodyTokens = SearchTokenizer.tokenizeForIndex(item.bodyText)
            val ocrTokens = if (existingHash == null) "" else loadAggregatedOcrTokens(item.recordId)

            replaceFtsRow(item.recordId, titleTokens, authorTokens, bodyTokens, ocrTokens, existingHash != null)

            withStatement(
                """
                INSERT INTO record_index_state(
                    record_id, text_hash, text_vec_status, capture_time, platform, record_type, source_app, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(record_id) DO UPDATE SET
                    text_hash = excluded.text_hash,
                    text_vec_status = ?, bge_vec_status = 0,
                    capture_time = excluded.capture_time,
                    platform = excluded.platform,
                    record_type = excluded.record_type,
                    source_app = excluded.source_app,
                    updated_at = excluded.updated_at
                """.trimIndent()
            ) { stmt ->
                stmt.bindLong(1, item.recordId)
                stmt.bindText(2, hash)
                stmt.bindLong(3, IndexStatus.PENDING.toLong())
                stmt.bindLong(4, item.captureTime)
                stmt.bindText(5, item.platform)
                stmt.bindText(6, item.recordType)
                stmt.bindText(7, item.sourceApp)
                stmt.bindLong(8, now)
                stmt.bindLong(9, IndexStatus.PENDING.toLong())
                stmt.step()
            }
        } else if (item.platform.isNotEmpty()) {
            withStatement(
                """
                UPDATE record_index_state
                SET capture_time = ?, platform = ?, record_type = ?, source_app = ?
                WHERE record_id = ?
                """.trimIndent()
            ) { stmt ->
                stmt.bindLong(1, item.captureTime)
                stmt.bindText(2, item.platform)
                stmt.bindText(3, item.recordType)
                stmt.bindText(4, item.sourceApp)
                stmt.bindLong(5, item.recordId)
                stmt.step()
            }
        }

        for (rawUrl in item.imageUrls) {
            val url = rawUrl.trim()
            if (url.isEmpty()) continue
            withStatement(
                """
                INSERT OR IGNORE INTO image_index_state(
                    record_id, image_url, ocr_text, download_status, ocr_status, vec_status, updated_at
                ) VALUES (?, ?, '', 0, 0, 0, ?)
                """.trimIndent()
            ) { stmt ->
                stmt.bindLong(1, item.recordId)
                stmt.bindText(2, url)
                stmt.bindLong(3, now)
                stmt.step()
            }
        }
    }

    fun updateTextVectorStatus(recordId: Long, status: Int, now: Long = System.currentTimeMillis(), mode: TextIndexMode = TextIndexMode.QUALITY) {
        synchronized(lock) {
            withStatement(
                "UPDATE record_index_state SET ${mode.statusColumn} = ?, updated_at = ? WHERE record_id = ?"
            ) { stmt ->
                stmt.bindLong(1, status.toLong())
                stmt.bindLong(2, now)
                stmt.bindLong(3, recordId)
                stmt.step()
            }
        }
    }

    fun nextTextPage(before: Long, limit: Int, mode: TextIndexMode = TextIndexMode.QUALITY): Map<Long, String> = synchronized(lock) {
        val page = LinkedHashMap<Long, String>(limit)
        withStatement(
            "SELECT record_id, text_hash FROM record_index_state " +
                "WHERE ${mode.statusColumn} = 0 AND record_id < ? ORDER BY record_id DESC LIMIT ?"
        ) { stmt ->
            stmt.bindLong(1, before)
            stmt.bindLong(2, limit.toLong())
            while (stmt.step()) page[stmt.getLong(0)] = stmt.getText(1)
        }
        page
    }

    fun prepareTextPage(documents: List<TextIndexDocument>, mode: TextIndexMode = TextIndexMode.QUALITY): List<TextIndexTask> = synchronized(lock) {
        val tasks = ArrayList<TextIndexTask>()
        val now = System.currentTimeMillis()
        inTx {
            // The record may have changed during ObjectBox loading / body rendering.
            withStatement(
                "SELECT text_hash FROM record_index_state WHERE record_id = ? AND ${mode.statusColumn} = 0"
            ) { check ->
                for (doc in documents) {
                    check.reset()
                    check.bindLong(1, doc.recordId)
                    if (!check.step() || check.getText(0) != doc.expectedHash) continue
                    if (doc.title.isBlank() && doc.body.isBlank()) {
                        updateTextVectorStatus(doc.recordId, IndexStatus.FAILED, now, mode)
                        continue
                    }
                    val title = doc.title.trim().take(DocumentInput.MAX_TITLE_CHARS).ifBlank { if (mode.isFast) "" else "none" }
                    val chunks = ensureChunksInternal(doc.recordId, doc.chunks, now, mode)
                    for (chunk in chunks) {
                        if (chunk.vecStatus != IndexStatus.PENDING) continue
                        val text = doc.textFor(chunk)
                        tasks.add(TextIndexTask(chunk.chunkId, DocumentInput(title, text)))
                    }
                    if (chunks.none { it.vecStatus == IndexStatus.PENDING }) {
                        finalizeRecordTextVectorStatus(doc.recordId, now, mode)
                    }
                }
            }
        }
        tasks
    }

    fun ensureTextChunks(
        recordId: Long,
        chunks: List<TextChunk>,
        now: Long = System.currentTimeMillis()
    ): List<PendingTextChunk> = synchronized(lock) {
        inTx { ensureChunksInternal(recordId, chunks, now) }
    }

    private fun ensureChunksInternal(recordId: Long, chunks: List<TextChunk>, now: Long, mode: TextIndexMode = TextIndexMode.QUALITY): List<PendingTextChunk> {
        val existing = loadTextChunksForRecordInternal(recordId, mode)
        if (existing.isNotEmpty()) return existing
        return withStatement(
            """
            INSERT INTO ${mode.chunks}(
                record_id, chunk_index, char_start, char_end, vec_status, updated_at
            ) VALUES (?, ?, ?, ?, 0, ?) RETURNING id
            """.trimIndent()
        ) { stmt ->
            chunks.map { chunk ->
                stmt.reset()
                stmt.bindLong(1, recordId)
                stmt.bindLong(2, chunk.index.toLong())
                stmt.bindLong(3, chunk.charStart.toLong())
                stmt.bindLong(4, chunk.charEnd.toLong())
                stmt.bindLong(5, now)
                check(stmt.step())
                PendingTextChunk(stmt.getLong(0), recordId, chunk.index, chunk.charStart, chunk.charEnd, IndexStatus.PENDING)
            }
        }
    }

    private fun loadTextChunksForRecordInternal(recordId: Long, mode: TextIndexMode): List<PendingTextChunk> {
        val result = ArrayList<PendingTextChunk>()
        withStatement(
            """
            SELECT id, record_id, chunk_index, char_start, char_end, vec_status
            FROM ${mode.chunks}
            WHERE record_id = ?
            ORDER BY chunk_index ASC
            """.trimIndent()
        ) { stmt ->
            stmt.bindLong(1, recordId)
            while (stmt.step()) {
                result.add(
                    PendingTextChunk(
                        chunkId = stmt.getLong(0),
                        recordId = stmt.getLong(1),
                        chunkIndex = stmt.getLong(2).toInt(),
                        charStart = stmt.getLong(3).toInt(),
                        charEnd = stmt.getLong(4).toInt(),
                        vecStatus = stmt.getLong(5).toInt()
                    )
                )
            }
        }
        return result
    }

    fun markTextChunkVectorStatus(
        chunkId: Long,
        vecStatus: Int,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            withStatement(
                "UPDATE text_chunk_index_state SET vec_status = ?, updated_at = ? WHERE id = ?"
            ) { stmt ->
                stmt.bindLong(1, vecStatus.toLong())
                stmt.bindLong(2, now)
                stmt.bindLong(3, chunkId)
                stmt.step()
            }
        }
    }

    /**
     * Recomputes `record_index_state.text_vec_status` from its chunks.
     * Returns true iff all chunks are DONE (so any legacy single-record vector can be removed).
     */
    fun finalizeRecordTextVectorStatus(
        recordId: Long,
        now: Long = System.currentTimeMillis(),
        mode: TextIndexMode = TextIndexMode.QUALITY
    ): Boolean = synchronized(lock) {
        var total = 0
        var pending = 0
        var failed = 0
        withStatement(
            "SELECT vec_status FROM ${mode.chunks} WHERE record_id = ?"
        ) { stmt ->
            stmt.bindLong(1, recordId)
            while (stmt.step()) {
                total++
                when (stmt.getLong(0).toInt()) {
                    IndexStatus.PENDING -> pending++
                    IndexStatus.FAILED -> failed++
                }
            }
        }
        val nextStatus = when {
            pending > 0 -> IndexStatus.PENDING
            total == 0 || failed > 0 -> IndexStatus.FAILED
            else -> IndexStatus.DONE
        }
        withStatement(
            "UPDATE record_index_state SET ${mode.statusColumn} = ?, updated_at = ? WHERE record_id = ?"
        ) { stmt ->
            stmt.bindLong(1, nextStatus.toLong())
            stmt.bindLong(2, now)
            stmt.bindLong(3, recordId)
            stmt.step()
        }
        nextStatus == IndexStatus.DONE
    }

    fun commitTextVectors(results: List<TextIndexResult>, mode: TextIndexMode = TextIndexMode.QUALITY): List<VectorChange> = synchronized(lock) {
        val now = System.currentTimeMillis()
        val records = LinkedHashSet<Long>()
        val changes = ArrayList<VectorChange>()
        inTx {
            // Chunk ids are AUTOINCREMENT. A stale result cannot finish a replacement record.
            withStatement(
                "UPDATE ${mode.chunks} SET vec_status = ?, updated_at = ? " +
                    "WHERE id = ? AND vec_status = 0 RETURNING record_id"
            ) { stmt ->
                for ((id, vector) in results) {
                    stmt.reset()
                    stmt.bindLong(1, if (vector == null) 2L else 1L)
                    stmt.bindLong(2, now)
                    stmt.bindLong(3, id)
                    if (!stmt.step()) continue
                    records.add(stmt.getLong(0))
                    if (vector != null) changes.add(VectorChange(VectorIndexStore.textChunkKey(id), vector, mode))
                }
            }
            for (id in records) {
                if (finalizeRecordTextVectorStatus(id, now, mode) && !mode.isFast) {
                    changes.add(VectorChange(VectorIndexStore.textKey(id), null))
                }
            }
            saveDelta(changes, mode)
        }
        changes
    }

    fun commitImageVector(id: Long, vector: FloatArray?): List<VectorChange> = synchronized(lock) {
        inTx {
            val updated = withStatement(
                "UPDATE image_index_state SET vec_status = ?, updated_at = ? " +
                    "WHERE id = ? AND vec_status = 0 RETURNING id"
            ) { stmt ->
                stmt.bindLong(1, if (vector == null) 2L else 1L)
                stmt.bindLong(2, System.currentTimeMillis())
                stmt.bindLong(3, id)
                stmt.step()
            }
            if (!updated || vector == null) return@inTx emptyList()
            listOf(VectorChange(VectorIndexStore.imageKey(id), vector)).also { saveDelta(it, TextIndexMode.QUALITY) }
        }
    }

    private fun saveDelta(changes: List<VectorChange>, mode: TextIndexMode) {
        if (changes.isEmpty()) return
        val bytes = ByteBuffer.allocate(mode.dimensions.toInt() * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val floats = bytes.asFloatBuffer()
        withStatement("INSERT OR REPLACE INTO ${mode.journal}(vector_key, payload) VALUES (?, ?)") { stmt ->
            for ((key, vector) in changes) {
                stmt.reset()
                stmt.bindLong(1, key)
                if (vector == null) {
                    stmt.bindNull(2)
                } else {
                    require(vector.size.toLong() == mode.dimensions)
                    floats.clear()
                    floats.put(vector)
                    stmt.bindBlob(2, bytes.array())
                }
                stmt.step()
            }
        }
    }

    fun pendingVectorChanges(mode: TextIndexMode = TextIndexMode.QUALITY): List<VectorChange> = synchronized(lock) {
        val changes = ArrayList<VectorChange>()
        connection.prepare("SELECT vector_key, payload FROM ${mode.journal}").use { stmt ->
            while (stmt.step()) {
                val vector = if (stmt.isNull(1)) null else {
                    val bytes = ByteBuffer.wrap(stmt.getBlob(1)).order(ByteOrder.LITTLE_ENDIAN)
                    FloatArray(mode.dimensions.toInt()).also { bytes.asFloatBuffer().get(it) }
                }
                changes.add(VectorChange(stmt.getLong(0), vector, mode))
            }
        }
        changes
    }

    fun clearVectorChanges(mode: TextIndexMode = TextIndexMode.QUALITY) = synchronized(lock) {
        connection.exec("DELETE FROM ${mode.journal};")
    }

    fun isTextChunkMigrationDone(): Boolean = synchronized(lock) {
        queryMeta(META_TEXT_CHUNK_MIGRATION) == META_DONE
    }

    fun markTextChunkMigrationDone() = synchronized(lock) {
        setMeta(META_TEXT_CHUNK_MIGRATION, META_DONE)
    }

    fun nextLegacyDoneTextRecordIds(afterRecordId: Long, limit: Int): List<Long> = synchronized(lock) {
        val result = ArrayList<Long>(limit)
        connection.prepare(
            """
            SELECT r.record_id
            FROM record_index_state r
            WHERE r.text_vec_status = ${IndexStatus.DONE}
              AND r.record_id > ?
              AND NOT EXISTS (
                  SELECT 1 FROM text_chunk_index_state c WHERE c.record_id = r.record_id
              )
            ORDER BY r.record_id ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.bindLong(1, afterRecordId)
            stmt.bindLong(2, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.getLong(0))
            }
        }
        result
    }

    fun resetRecordsToPendingForChunking(
        recordIds: List<Long>,
        now: Long = System.currentTimeMillis()
    ) {
        if (recordIds.isEmpty()) return
        synchronized(lock) {
            inTx {
                connection.prepare(
                    "UPDATE record_index_state SET text_vec_status = 0, updated_at = ? WHERE record_id = ?"
                ).use { stmt ->
                    for (id in recordIds) {
                        stmt.reset()
                        stmt.bindLong(1, now)
                        stmt.bindLong(2, id)
                        stmt.step()
                    }
                }
            }
        }
    }

    fun markImageDownloaded(
        imageId: Long,
        downloadStatus: Int,
        markDownstreamFailedIfDownloadFailed: Boolean = true,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            if (downloadStatus == IndexStatus.FAILED && markDownstreamFailedIfDownloadFailed) {
                withStatement(
                    """
                    UPDATE image_index_state
                    SET download_status = 2,
                        ocr_status = CASE WHEN ocr_status = 0 THEN 2 ELSE ocr_status END,
                        vec_status = CASE WHEN vec_status = 0 THEN 2 ELSE vec_status END,
                        updated_at = ?
                    WHERE id = ?
                    """.trimIndent()
                ) { stmt ->
                    stmt.bindLong(1, now)
                    stmt.bindLong(2, imageId)
                    stmt.step()
                }
            } else {
                withStatement(
                    "UPDATE image_index_state SET download_status = ?, updated_at = ? WHERE id = ?"
                ) { stmt ->
                    stmt.bindLong(1, downloadStatus.toLong())
                    stmt.bindLong(2, now)
                    stmt.bindLong(3, imageId)
                    stmt.step()
                }
            }
        }
    }

    fun markImageOcrResult(
        imageId: Long,
        recordId: Long,
        ocrText: String?,
        ocrStatus: Int,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            inTx {
                if (ocrText != null) {
                    withStatement(
                        """
                        UPDATE image_index_state
                        SET ocr_text = ?, ocr_status = ?, updated_at = ?
                        WHERE id = ?
                        """.trimIndent()
                    ) { stmt ->
                        stmt.bindText(1, ocrText)
                        stmt.bindLong(2, ocrStatus.toLong())
                        stmt.bindLong(3, now)
                        stmt.bindLong(4, imageId)
                        stmt.step()
                    }
                    refreshFtsOcrColumn(recordId)
                } else {
                    withStatement(
                        "UPDATE image_index_state SET ocr_status = ?, updated_at = ? WHERE id = ?"
                    ) { stmt ->
                        stmt.bindLong(1, ocrStatus.toLong())
                        stmt.bindLong(2, now)
                        stmt.bindLong(3, imageId)
                        stmt.step()
                    }
                }
            }
        }
    }

    fun markImageVectorResult(
        imageId: Long,
        vecStatus: Int,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            withStatement(
                "UPDATE image_index_state SET vec_status = ?, updated_at = ? WHERE id = ?"
            ) { stmt ->
                stmt.bindLong(1, vecStatus.toLong())
                stmt.bindLong(2, now)
                stmt.bindLong(3, imageId)
                stmt.step()
            }
        }
    }

    fun nextPendingTextRecordIds(limit: Int, mode: TextIndexMode = TextIndexMode.QUALITY): List<Long> = synchronized(lock) {
        val result = ArrayList<Long>(limit)
        withStatement(
            "SELECT record_id FROM record_index_state WHERE ${mode.statusColumn} = 0 ORDER BY record_id DESC LIMIT ?"
        ) { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.getLong(0))
            }
        }
        result
    }

    fun nextPendingDownloadOrOcrImages(limit: Int): List<PendingImageTask> = synchronized(lock) {
        val result = ArrayList<PendingImageTask>(limit)
        withStatement(
            """
            SELECT id, record_id, image_url, download_status, ocr_status, vec_status
            FROM image_index_state INDEXED BY idx_pending_image
            WHERE download_status = 0 OR (download_status = 1 AND ocr_status = 0)
            ORDER BY record_id DESC, id ASC
            LIMIT ?
            """.trimIndent()
        ) { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.readImageTask())
            }
        }
        result
    }

    fun nextPendingVectorImages(limit: Int): List<PendingImageTask> = synchronized(lock) {
        val result = ArrayList<PendingImageTask>(limit)
        withStatement(
            """
            SELECT id, record_id, image_url, download_status, ocr_status, vec_status
            FROM image_index_state INDEXED BY idx_ready_image
            WHERE vec_status = 0 AND download_status = 1
            ORDER BY record_id DESC, id ASC
            LIMIT ?
            """.trimIndent()
        ) { stmt ->
            stmt.bindLong(1, limit.toLong())
            while (stmt.step()) {
                result.add(stmt.readImageTask())
            }
        }
        result
    }

    private fun SQLiteStatement.readImageTask() = PendingImageTask(
        imageId = getLong(0),
        recordId = getLong(1),
        imageUrl = getText(2),
        downloadStatus = getLong(3).toInt(),
        ocrStatus = getLong(4).toInt(),
        vecStatus = getLong(5).toInt()
    )

    /**
     * Only this connection writes the search database. Temporary counters participate
     * in the same transactions (including rollbacks) and are rebuilt once on open.
     * Progress reads then touch five rows regardless of archive size or OCR text length.
     */
    private fun initProgressCounts() {
        connection.exec(
            "CREATE TEMP TABLE progress (stage TEXT PRIMARY KEY, pending INTEGER, done INTEGER, failed INTEGER)"
        )
        fun track(
            table: String,
            column: String,
            watched: String = column,
            value: (String) -> String = { prefix -> "$prefix$column" }
        ) {
            val status = value("")
            connection.exec(
                "INSERT INTO progress SELECT '$column', COUNT(*) FILTER (WHERE $status = 0), " +
                    "COUNT(*) FILTER (WHERE $status = 1), COUNT(*) FILTER (WHERE $status = 2) FROM $table"
            )
            fun trigger(event: String, clause: String, old: String, new: String) {
                connection.exec(
                    """
                    CREATE TEMP TRIGGER progress_${column}_$event AFTER $clause
                    BEGIN
                        UPDATE progress SET
                            pending = pending + ($new = 0) - ($old = 0),
                            done = done + ($new = 1) - ($old = 1),
                            failed = failed + ($new = 2) - ($old = 2)
                        WHERE stage = '$column';
                    END
                    """.trimIndent()
                )
            }
            val old = value("OLD.")
            val new = value("NEW.")
            trigger("insert", "INSERT ON $table", "-1", new)
            trigger("delete", "DELETE ON $table", old, "-1")
            trigger("update", "UPDATE OF $watched ON $table WHEN $new != $old", old, new)
        }
        for (mode in TextIndexMode.entries) track("record_index_state", mode.statusColumn)
        track("image_index_state", "download_status")
        track("image_index_state", "ocr_status")
        track("image_index_state", "vec_status")
        // Normally download and OCR are both pending. A cache miss can requeue
        // only the download, so use the union and count each image exactly once.
        track("image_index_state", "image", "download_status, ocr_status") { prefix ->
            "(CASE WHEN ${prefix}download_status = 1 THEN ${prefix}ocr_status ELSE ${prefix}download_status END)"
        }
    }

    fun getIndexingCounts(mode: TextIndexMode = TextIndexMode.QUALITY): IndexingCounts = synchronized(lock) {
        withStatement(
            """
            SELECT t.pending, t.done, t.failed, d.pending, d.done, d.failed,
                   o.pending, o.done, v.pending, v.done, v.failed, i.pending, i.failed
            FROM progress t, progress d, progress o, progress v, progress i
            WHERE t.stage = '${mode.statusColumn}' AND d.stage = 'download_status'
              AND o.stage = 'ocr_status' AND v.stage = 'vec_status' AND i.stage = 'image'
            """.trimIndent()
        ) { stmt ->
            check(stmt.step())
            IndexingCounts(
                pendingText = stmt.getLong(0).toInt(), doneText = stmt.getLong(1).toInt(),
                failedText = stmt.getLong(2).toInt(), pendingDownload = stmt.getLong(3).toInt(),
                doneDownload = stmt.getLong(4).toInt(), failedDownload = stmt.getLong(5).toInt(),
                pendingOcr = stmt.getLong(6).toInt(), doneOcr = stmt.getLong(7).toInt(),
                pendingImageVec = stmt.getLong(8).toInt(), doneImageVec = stmt.getLong(9).toInt(),
                failedImageVec = stmt.getLong(10).toInt(),
                pendingImages = stmt.getLong(11).toInt(), failedImages = stmt.getLong(12).toInt()
            )
        }
    }

    fun searchTextExact(
        query: String,
        limit: Int = 50,
        filter: SearchFilter = SearchFilter()
    ): List<FtsHit> {
        val ftsQuery = SearchTokenizer.buildTextColumnQuery(query) ?: return emptyList()
        return synchronized(lock) {
            val hits = ArrayList<FtsHit>(limit)
            val metaClause = buildMetadataClause(filter, alias = "s")
            val sql = if (metaClause == null) {
                """
                SELECT rowid, bm25(records_fts, 3.0, 2.0, 1.0, 0.0) AS score
                FROM records_fts
                WHERE records_fts MATCH ?
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            } else {
                """
                SELECT records_fts.rowid, bm25(records_fts, 3.0, 2.0, 1.0, 0.0) AS score
                FROM records_fts
                JOIN record_index_state s ON s.record_id = records_fts.rowid
                WHERE records_fts MATCH ? AND ${metaClause.sql}
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            }
            connection.prepare(sql).use { stmt ->
                var bindIdx = 1
                stmt.bindText(bindIdx++, ftsQuery)
                if (metaClause != null) {
                    bindIdx = metaClause.bindArgs(stmt, bindIdx)
                }
                stmt.bindLong(bindIdx, limit.toLong())
                while (stmt.step()) {
                    hits.add(FtsHit(recordId = stmt.getLong(0), bm25Score = stmt.getDouble(1)))
                }
            }
            hits
        }
    }

    fun searchOcrExact(
        query: String,
        limit: Int = 50,
        filter: SearchFilter = SearchFilter()
    ): List<OcrFtsHit> {
        val ftsQuery = SearchTokenizer.buildOcrColumnQuery(query) ?: return emptyList()
        return synchronized(lock) {
            val hits = ArrayList<FtsHit>(limit)
            val metaClause = buildMetadataClause(filter, alias = "s")
            val sql = if (metaClause == null) {
                """
                SELECT rowid, bm25(records_fts, 0.0, 0.0, 0.0, 1.0) AS score
                FROM records_fts
                WHERE records_fts MATCH ?
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            } else {
                """
                SELECT records_fts.rowid, bm25(records_fts, 0.0, 0.0, 0.0, 1.0) AS score
                FROM records_fts
                JOIN record_index_state s ON s.record_id = records_fts.rowid
                WHERE records_fts MATCH ? AND ${metaClause.sql}
                ORDER BY score ASC
                LIMIT ?
                """.trimIndent()
            }
            connection.prepare(sql).use { stmt ->
                var bindIdx = 1
                stmt.bindText(bindIdx++, ftsQuery)
                if (metaClause != null) {
                    bindIdx = metaClause.bindArgs(stmt, bindIdx)
                }
                stmt.bindLong(bindIdx, limit.toLong())
                while (stmt.step()) {
                    hits.add(FtsHit(recordId = stmt.getLong(0), bm25Score = stmt.getDouble(1)))
                }
            }
            if (hits.isEmpty()) return@synchronized emptyList()

            val ocrByRecord = loadOcrTextsInternal(hits.map { it.recordId })
            val terms = SearchTokenizer.extractHighlightTerms(query)
            hits.map { hit ->
                val images = ocrByRecord[hit.recordId].orEmpty()
                val matched = images.filter { info ->
                    terms.any { term -> info.ocrText.contains(term, ignoreCase = true) }
                }.ifEmpty {
                    images.take(1)
                }
                OcrFtsHit(
                    recordId = hit.recordId,
                    bm25Score = hit.bm25Score,
                    matchedImages = matched.map { MatchedOcrImage(it.imageId, it.imageUrl, it.ocrText) }
                )
            }
        }
    }

    fun filterRecordIds(recordIds: List<Long>, filter: SearchFilter): Set<Long> {
        if (recordIds.isEmpty()) return emptySet()
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return recordIds.toSet()
        val distinctIds = recordIds.distinct()
        return synchronized(lock) {
            val placeholders = distinctIds.joinToString(",") { "?" }
            val matched = HashSet<Long>(distinctIds.size)
            connection.prepare(
                "SELECT s.record_id FROM record_index_state s WHERE s.record_id IN ($placeholders) AND ${metaClause.sql}"
            ).use { stmt ->
                var bindIdx = 1
                for (id in distinctIds) {
                    stmt.bindLong(bindIdx++, id)
                }
                metaClause.bindArgs(stmt, bindIdx)
                while (stmt.step()) {
                    matched.add(stmt.getLong(0))
                }
            }
            matched
        }
    }

    /** Page by immutable chunk id. A broad filter must not discard older matches. */
    fun fastTextKeyPage(filter: SearchFilter, afterId: Long, limit: Int): LongArray = synchronized(lock) {
        val meta = buildMetadataClause(filter, "s")
        if (filter.hasMetadataFilter && meta == null) return@synchronized LongArray(0)
        val join = if (meta == null) "" else "JOIN record_index_state s ON c.record_id = s.record_id"
        val criteria = if (meta == null) "" else "AND ${meta.sql}"
        val keys = LongArray(limit)
        var count = 0
        connection.prepare(
            "SELECT c.id FROM bge_chunks c $join WHERE c.id > ? AND c.vec_status = 1 $criteria ORDER BY c.id LIMIT ?"
        ).use { stmt ->
            stmt.bindLong(1, afterId)
            val last = meta?.bindArgs?.invoke(stmt, 2) ?: 2
            stmt.bindLong(last, limit.toLong())
            while (stmt.step()) keys[count++] = VectorIndexStore.textChunkKey(stmt.getLong(0))
        }
        if (count == limit) keys else keys.copyOf(count)
    }

    fun getMatchingTextVectorKeys(
        filter: SearchFilter,
        maxRecords: Int = 5000,
        maxChunkKeys: Int = 25000
    ): LongArray {
        if (!filter.hasMetadataFilter) return LongArray(0)
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return LongArray(0)
        return synchronized(lock) {
            val keys = ArrayList<Long>()
            connection.prepare(
                """
                SELECT c.id
                FROM text_chunk_index_state c
                JOIN record_index_state s ON c.record_id = s.record_id
                WHERE c.vec_status = ${IndexStatus.DONE} AND ${metaClause.sql}
                ORDER BY s.capture_time DESC, c.chunk_index ASC
                LIMIT $maxChunkKeys
                """.trimIndent()
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    keys.add(VectorIndexStore.textChunkKey(stmt.getLong(0)))
                }
            }
            connection.prepare(
                """
                SELECT s.record_id
                FROM record_index_state s
                WHERE s.text_vec_status = ${IndexStatus.DONE}
                  AND ${metaClause.sql}
                  AND NOT EXISTS (
                      SELECT 1 FROM text_chunk_index_state c WHERE c.record_id = s.record_id
                  )
                ORDER BY s.capture_time DESC
                LIMIT $maxRecords
                """.trimIndent()
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    keys.add(VectorIndexStore.textKey(stmt.getLong(0)))
                }
            }
            keys.toLongArray()
        }
    }

    fun getTextChunkInfoByIds(chunkIds: List<Long>, mode: TextIndexMode = TextIndexMode.QUALITY): Map<Long, TextChunkInfo> {
        if (chunkIds.isEmpty()) return emptyMap()
        return synchronized(lock) {
            val distinct = chunkIds.distinct()
            val placeholders = distinct.joinToString(",") { "?" }
            val result = LinkedHashMap<Long, TextChunkInfo>(distinct.size)
            connection.prepare(
                """
                SELECT id, record_id, chunk_index, char_start, char_end
                FROM ${mode.chunks}
                WHERE id IN ($placeholders)
                """.trimIndent()
            ).use { stmt ->
                distinct.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                while (stmt.step()) {
                    val info = TextChunkInfo(
                        chunkId = stmt.getLong(0),
                        recordId = stmt.getLong(1),
                        chunkIndex = stmt.getLong(2).toInt(),
                        charStart = stmt.getLong(3).toInt(),
                        charEnd = stmt.getLong(4).toInt()
                    )
                    result[info.chunkId] = info
                }
            }
            result
        }
    }

    fun getMatchingRecordIds(filter: SearchFilter, limit: Int = 5000): List<Long> {
        if (!filter.hasMetadataFilter) return emptyList()
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return emptyList()
        return synchronized(lock) {
            val result = ArrayList<Long>()
            connection.prepare(
                "SELECT s.record_id FROM record_index_state s WHERE s.text_vec_status = ${IndexStatus.DONE} AND ${metaClause.sql} ORDER BY s.capture_time DESC LIMIT $limit"
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    result.add(stmt.getLong(0))
                }
            }
            result
        }
    }

    fun getMatchingImageIds(filter: SearchFilter, limit: Int = 5000): List<Long> {
        if (!filter.hasMetadataFilter) return emptyList()
        val metaClause = buildMetadataClause(filter, alias = "s") ?: return emptyList()
        return synchronized(lock) {
            val result = ArrayList<Long>()
            connection.prepare(
                "SELECT i.id FROM image_index_state i JOIN record_index_state s ON i.record_id = s.record_id WHERE i.vec_status = ${IndexStatus.DONE} AND ${metaClause.sql} ORDER BY s.capture_time DESC LIMIT $limit"
            ).use { stmt ->
                metaClause.bindArgs(stmt, 1)
                while (stmt.step()) {
                    result.add(stmt.getLong(0))
                }
            }
            result
        }
    }

    private class MetadataSqlClause(
        val sql: String,
        val bindArgs: (SQLiteStatement, Int) -> Int
    )

    private fun buildMetadataClause(filter: SearchFilter, alias: String): MetadataSqlClause? {
        if (!filter.hasMetadataFilter) return null
        val conditions = ArrayList<String>(4)
        val binders = ArrayList<(SQLiteStatement, Int) -> Int>()

        filter.startMillis?.let { start ->
            conditions.add("$alias.capture_time >= ?")
            binders.add { stmt, idx -> stmt.bindLong(idx, start); idx + 1 }
        }
        filter.endMillis?.let { end ->
            conditions.add("$alias.capture_time <= ?")
            binders.add { stmt, idx -> stmt.bindLong(idx, end); idx + 1 }
        }
        if (filter.platforms.isNotEmpty()) {
            val placeholders = filter.platforms.joinToString(",") { "?" }
            conditions.add("$alias.platform IN ($placeholders)")
            val platformList = filter.platforms.toList()
            binders.add { stmt, startIdx ->
                var idx = startIdx
                for (platform in platformList) stmt.bindText(idx++, platform)
                idx
            }
        }
        if (filter.types.isNotEmpty()) {
            val pairs = filter.types.mapNotNull { key ->
                if (':' in key) {
                    key.substringBefore(':') to key.substringAfter(':')
                } else {
                    val inferredPlatform = com.melonhu.indexrecord.presentation.RecordContentPolicy.platformFromFilterTypeKey(key)
                    if (inferredPlatform.isNotBlank() && inferredPlatform != key) inferredPlatform to key else null
                }
            }
            if (pairs.isNotEmpty()) {
                val orExpr = pairs.joinToString(" OR ") { "($alias.platform = ? AND $alias.record_type = ?)" }
                conditions.add("($orExpr)")
                binders.add { stmt, startIdx ->
                    var idx = startIdx
                    for ((plat, type) in pairs) {
                        stmt.bindText(idx++, plat)
                        stmt.bindText(idx++, type)
                    }
                    idx
                }
            }
        }
        if (conditions.isEmpty()) return null
        val joined = conditions.joinToString(" AND ")
        return MetadataSqlClause(joined) { stmt, startIdx ->
            var idx = startIdx
            for (binder in binders) {
                idx = binder(stmt, idx)
            }
            idx
        }
    }

    fun getImageInfoByIds(imageIds: List<Long>): Map<Long, IndexedImageInfo> {
        if (imageIds.isEmpty()) return emptyMap()
        return synchronized(lock) {
            val placeholders = imageIds.joinToString(",") { "?" }
            val result = LinkedHashMap<Long, IndexedImageInfo>(imageIds.size)
            connection.prepare(
                "SELECT id, record_id, image_url, ocr_text FROM image_index_state WHERE id IN ($placeholders)"
            ).use { stmt ->
                imageIds.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                while (stmt.step()) {
                    val info = IndexedImageInfo(
                        imageId = stmt.getLong(0),
                        recordId = stmt.getLong(1),
                        imageUrl = stmt.getText(2),
                        ocrText = stmt.getText(3)
                    )
                    result[info.imageId] = info
                }
            }
            result
        }
    }

    fun resetFailedToPending(mode: TextIndexMode = TextIndexMode.QUALITY) = synchronized(lock) {
        inTx {
            connection.exec("UPDATE record_index_state SET ${mode.statusColumn} = 0 WHERE ${mode.statusColumn} = 2;")
            connection.exec("UPDATE ${mode.chunks} SET vec_status = 0 WHERE vec_status = 2;")
            connection.exec("UPDATE image_index_state SET download_status = 0 WHERE download_status = 2;")
            connection.exec("UPDATE image_index_state SET ocr_status = 0 WHERE ocr_status = 2;")
            connection.exec("UPDATE image_index_state SET vec_status = 0 WHERE vec_status = 2;")
        }
    }

    fun clearAll() = synchronized(lock) {
        inTx {
            for (mode in TextIndexMode.entries) {
                connection.exec("DELETE FROM ${mode.journal};")
                connection.exec("DELETE FROM ${mode.chunks};")
            }
            connection.exec("DELETE FROM records_fts;")
            connection.exec("DELETE FROM record_index_state;")
            connection.exec("DELETE FROM image_index_state;")
            setMeta(META_TEXT_CHUNK_MIGRATION, META_DONE)
        }
    }

    override fun close() {
        synchronized(lock) {
            statements.values.forEach { it.close() }
            statements.clear()
            connection.close()
        }
    }

    private fun refreshFtsOcrColumn(recordId: Long) {
        val ocrTokens = loadAggregatedOcrTokens(recordId)
        withStatement("UPDATE records_fts SET ocr_tokens = ? WHERE rowid = ? AND ocr_tokens != ?") { stmt ->
            stmt.bindText(1, ocrTokens)
            stmt.bindLong(2, recordId)
            stmt.bindText(3, ocrTokens)
            stmt.step()
        }
    }

    private fun replaceFtsRow(
        recordId: Long,
        titleTokens: String,
        authorTokens: String,
        bodyTokens: String,
        ocrTokens: String,
        replace: Boolean
    ) {
        if (replace) {
            withStatement("DELETE FROM records_fts WHERE rowid = ?") { stmt ->
                stmt.bindLong(1, recordId)
                stmt.step()
            }
        }
        withStatement(
            """
            INSERT INTO records_fts(rowid, title_tokens, author_tokens, body_tokens, ocr_tokens)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent()
        ) { stmt ->
            stmt.bindLong(1, recordId)
            stmt.bindText(2, titleTokens)
            stmt.bindText(3, authorTokens)
            stmt.bindText(4, bodyTokens)
            stmt.bindText(5, ocrTokens)
            stmt.step()
        }
    }

    private fun loadAggregatedOcrTokens(recordId: Long): String {
        val parts = ArrayList<String>()
        withStatement(
            "SELECT ocr_text FROM image_index_state WHERE record_id = ? AND ocr_text != ''"
        ) { stmt ->
            stmt.bindLong(1, recordId)
            while (stmt.step()) {
                val text = stmt.getText(0)
                if (text.isNotBlank()) parts.add(text)
            }
        }
        if (parts.isEmpty()) return ""
        return SearchTokenizer.tokenizeForIndex(parts.joinToString("\n"))
    }

    private fun loadOcrTextsInternal(recordIds: List<Long>): Map<Long, List<IndexedImageInfo>> {
        if (recordIds.isEmpty()) return emptyMap()
        val placeholders = recordIds.joinToString(",") { "?" }
        val result = LinkedHashMap<Long, MutableList<IndexedImageInfo>>()
        connection.prepare(
            """
            SELECT id, record_id, image_url, ocr_text
            FROM image_index_state
            WHERE record_id IN ($placeholders) AND ocr_text != ''
            """.trimIndent()
        ).use { stmt ->
            recordIds.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
            while (stmt.step()) {
                val info = IndexedImageInfo(
                    imageId = stmt.getLong(0),
                    recordId = stmt.getLong(1),
                    imageUrl = stmt.getText(2),
                    ocrText = stmt.getText(3)
                )
                result.getOrPut(info.recordId) { ArrayList() }.add(info)
            }
        }
        return result
    }

    private fun querySingleText(sql: String, arg: Long): String? =
        withStatement(sql) { stmt ->
            stmt.bindLong(1, arg)
            if (stmt.step()) stmt.getText(0) else null
        }

    private inline fun <R> inTx(block: () -> R): R {
        connection.exec("BEGIN IMMEDIATE;")
        try {
            val result = block()
            connection.exec("COMMIT;")
            return result
        } catch (t: Throwable) {
            runCatching { connection.exec("ROLLBACK;") }
            throw t
        }
    }

    private fun SQLiteConnection.exec(sql: String) {
        prepare(sql).use { it.step() }
    }

    private inline fun <R> SQLiteStatement.use(block: (SQLiteStatement) -> R): R {
        try {
            return block(this)
        } finally {
            close()
        }
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val hex = (b.toInt() and 0xFF).toString(16)
                if (hex.length == 1) append('0')
                append(hex)
            }
        }
    }

    companion object {
        private const val META_TEXT_CHUNK_MIGRATION = "text_chunk_migration_v1"
        private const val META_DONE = "done"
    }
}
