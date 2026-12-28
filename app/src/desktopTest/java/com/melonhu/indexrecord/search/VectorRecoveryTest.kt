package com.melonhu.indexrecord.search
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

class VectorRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun checkReopen(removeFastSnapshot: Boolean) {
        val database = File(tmp.root, "audit.sqlite").absolutePath
        val quality = File(tmp.root, "quality.usearch")
        val fast = File(tmp.root, "fast.usearch")
        val mode = TextIndexMode.FAST
        SearchFtsStore(database).use { fts ->
            VectorIndexStore(quality).use { index ->
                val writer = SearchVectorWriter(fts, index, fast)
                writer.upsertRecords(listOf(RecordTextInput(1L, "测试", "", "正文", emptyList(), platform = "demo")))
                val hash = fts.nextTextPage(Long.MAX_VALUE, 1, mode).getValue(1L)
                val task = fts.prepareTextPage(listOf(TextIndexDocument(1, hash, "测试", "正文")), mode).single()
                writer.writeText(listOf(TextIndexResult(task.chunkId, FloatArray(512).also { it[0] = 1f })), mode)
                writer.flush()
                assertTrue(fts.pendingVectorChanges(mode).isEmpty())
                assertEquals(1L, writer.store(mode).size())
                writer.store(mode).close()
            }
        }
        if (removeFastSnapshot) assertTrue(fast.delete())
        SearchFtsStore(database).use { fts ->
            VectorIndexStore(quality).use { index ->
                val writer = SearchVectorWriter(fts, index, fast)
                writer.store(mode).use { loaded ->
                    val done = fts.getIndexingCounts(mode).doneText.toLong()
                    val pending = fts.nextPendingTextRecordIds(10, mode)
                    assertEquals(if (removeFastSnapshot) listOf(1L) else emptyList<Long>(), pending)
                    assertEquals(if (removeFastSnapshot) 0L else 1L, done)
                    assertEquals("pending=$pending", done, loaded.size())
                }
            }
        }
    }
    @Test fun normalReopen() = checkReopen(false)
    @Test fun lostFastSnapshotMustInvalidateDoneRows() = checkReopen(true)

    @Test fun journalRecoversAfterInterruptedWriteAndModesAreIsolated() {
        val database = File(tmp.root, "journal.sqlite").absolutePath
        val quality = File(tmp.root, "quality.usearch")
        val fast = File(tmp.root, "fast.usearch")
        SearchFtsStore(database).use { fts ->
            fts.upsertRecordsLight(listOf(RecordTextInput(1L, "中文", "", "正文", emptyList(), platform = "demo")))
            // Simulate a stop after the SQL commit, before applying either native write.
            for (mode in TextIndexMode.entries) {
                val hash = fts.nextTextPage(Long.MAX_VALUE, 1, mode).getValue(1L)
                val task = fts.prepareTextPage(listOf(TextIndexDocument(1, hash, "中文", "正文")), mode).single()
                val unit = FloatArray(mode.dimensions.toInt()).apply { this[0] = 1f }
                fts.commitTextVectors(listOf(TextIndexResult(task.chunkId, unit)), mode)
            }
        }
        SearchFtsStore(database).use { fts ->
            VectorIndexStore(quality).use { index ->
                val writer = SearchVectorWriter(fts, index, fast)
                writer.flush()
                assertEquals(1L, index.size())
                writer.store(TextIndexMode.FAST).use { assertEquals(1L, it.size()) }
            }
        }
        fast.writeBytes(byteArrayOf(1, 2, 3))
        SearchFtsStore(database).use { fts ->
            VectorIndexStore(quality).use { index ->
                val writer = SearchVectorWriter(fts, index, fast)
                assertEquals(1L, index.size())
                assertEquals(1, fts.getIndexingCounts().doneText)
                writer.store(TextIndexMode.FAST).use { assertEquals(0L, it.size()) }
                assertEquals(listOf(1L), fts.nextPendingTextRecordIds(10, TextIndexMode.FAST))
            }
        }
    }

    @Test fun deferredOcrIsReconciledAfterReopening() {
        val path = File(tmp.root, "images.sqlite").absolutePath
        SearchFtsStore(path).use { fts ->
            fts.upsertRecordsLight(listOf(RecordTextInput(1L, "图", "", "", listOf("link"), platform = "demo")))
            val task = fts.nextPendingDownloadOrOcrImages(1).single()
            fts.commitOcr(listOf(OcrUpdate(task.imageId, 1, "故宫", IndexStatus.DONE)), deferRefresh = true)
        }
        SearchFtsStore(path).use { fts ->
            assertEquals(1, fts.searchOcrExact("故宫").size)
            assertEquals(0, fts.flushOcr())
        }
    }

    @Test fun onlyStrongImageMatchOnLastPageWinsGlobalTopK() {
        SearchFtsStore(":memory:").use { db ->
            db.upsertRecordsLight((1L..5001L).map { id ->
                RecordTextInput(id, "", "", "", listOf("https://example.org/$id.png"), 5002L - id, "demo")
            })
            val ids = db.nextPendingDownloadOrOcrImages(5001).map { it.imageId }.sorted()
            assertEquals(5001, ids.size)
            for (id in ids) {
                db.markImageDownloaded(id, IndexStatus.DONE)
                db.markImageVectorResult(id, IndexStatus.DONE)
            }
            VectorIndexStore(File(tmp.root, "images.usearch")).use { index ->
                val query = FloatArray(768).also { it[0] = 1f }
                val other = FloatArray(768).also { it[1] = 1f }
                // One real JNI candidate on each page. Only the oldest match is relevant.
                index.applyChanges(listOf(
                    VectorChange(VectorIndexStore.imageKey(ids.first()), other),
                    VectorChange(VectorIndexStore.imageKey(ids.last()), query)
                ))
                val hits = kotlinx.coroutines.runBlocking {
                    db.searchImageRecords(index, query, SearchFilter(platforms = setOf("demo")), 1)
                }
                assertEquals(ids.last(), hits.single().first.imageId)
                assertEquals(1f, hits.single().second, 0.001f)
            }
        }
    }

    @Test fun legacyMigrationPreservesShortAndImageVectorsAfterCheckpoint() = migrateAndReopen(true)
    @Test fun legacyMigrationPreservesShortAndImageVectorsDuringReplay() = migrateAndReopen(false)

    private fun migrateAndReopen(checkpoint: Boolean) {
        val path = File(tmp.root, "legacy.db").path
        val quality = File(tmp.root, "quality.usearch")
        val fast = File(tmp.root, "fast.usearch")
        val vector = FloatArray(768).also { it[0] = 1f }
        var imageId: Long
        SearchFtsStore(path).use { db ->
            db.upsertRecordsLight(listOf(
                RecordTextInput(1L, "", "", "长".repeat(800), emptyList()),
                RecordTextInput(2L, "", "", "短", listOf("photo"))
            ))
            for (id in 1L..2L) db.updateTextVectorStatus(id, IndexStatus.DONE)
            VectorIndexStore(quality).use { index ->
                index.applyChanges((1L..2L).map { VectorChange(it, vector) })
                index.flushIfDirty()
                val writer = SearchVectorWriter(db, index, fast)
                writer.migrateLegacyRecords(listOf(1L))
                assertFalse(index.contains(1L))
                imageId = db.nextPendingDownloadOrOcrImages(1).single().imageId
                db.markImageDownloaded(imageId, IndexStatus.DONE)
                if (checkpoint) {
                    writer.writeImage(imageId, vector)
                    writer.flush()
                    assertTrue(db.pendingVectorChanges().isEmpty())
                } else {
                    db.commitImageVector(imageId, vector)
                    assertEquals(2, db.pendingVectorChanges().size)
                }
            }
        }
        SearchFtsStore(path).use { db ->
            VectorIndexStore(quality).use { index ->
                SearchVectorWriter(db, index, fast)
                assertEquals(1, db.getIndexingCounts().doneText)
                assertEquals(1, db.getIndexingCounts().doneImageVec)
                assertEquals(listOf(1L), db.nextPendingTextRecordIds(3))
                assertTrue(index.contains(VectorIndexStore.textKey(2L)))
                assertTrue(index.contains(VectorIndexStore.imageKey(imageId)))
                assertEquals(2L, index.size())
            }
        }
    }

    @Test fun longDocumentsDoNotConsumeOtherRecordsSlots() {
        val mode = TextIndexMode.FAST
        val filter = SearchFilter(platforms = setOf("demo"))
        SearchFtsStore(":memory:").use { db ->
            VectorIndexStore(File(tmp.root, "quality.usearch")).use { index ->
                val writer = SearchVectorWriter(db, index, File(tmp.root, "fast.usearch"))
                val records = (1L..25L).map { id ->
                    val body = if (id <= 4) "甲".repeat(30000) else "乙"
                    RecordTextInput(id, "", "", body, emptyList(), platform = "demo")
                }
                writer.upsertRecords(records)
                val page = db.nextTextPage(Long.MAX_VALUE, 32, mode)
                val tasks = db.prepareTextPage(records.map {
                    TextIndexDocument(it.recordId, page.getValue(it.recordId), "", it.bodyText,
                        TextChunker.chunk(it.bodyText, overlap = 32))
                }, mode)
                assertEquals(277, tasks.size)
                val query = FloatArray(512).apply { this[0] = 1f }
                val other = FloatArray(512).apply { this[0] = 0.8f; this[1] = 0.6f }
                writer.writeText(tasks.map {
                    TextIndexResult(it.chunkId, if (it.input.text.startsWith("甲")) query else other)
                }, mode)
                writer.store(mode).use { loaded ->
                    val result = kotlinx.coroutines.runBlocking { db.searchTextRecords(loaded, query, mode, filter, 60) }
                    assertEquals((1L..25L).toSet(), result.hits.map { it.id }.toSet())
                    assertEquals((1L..4L).toSet(), result.hits.take(4).map { it.id }.toSet())
                    assertEquals(25, result.bestChunksByRecord.size)
                }
            }
        }
    }

    @Test fun manyPhotosStillLeaveRoomForTheNextRecordAndPreserveMultipleMatches() {
        SearchFtsStore(":memory:").use { db ->
            db.upsertRecordsLight(listOf(
                RecordTextInput(1, "", "", "", (1..5).map { "photo$it" }, platform = "demo"),
                RecordTextInput(2, "", "", "", listOf("second"), platform = "demo")
            ))
            VectorIndexStore(File(tmp.root, "images.usearch")).use { index ->
                val query = FloatArray(768).apply { this[0] = 1f }
                val other = FloatArray(768).apply { this[0] = 0.8f; this[1] = 0.6f }
                for (task in db.nextPendingDownloadOrOcrImages(10)) {
                    db.markImageDownloaded(task.imageId, IndexStatus.DONE)
                    index.applyChanges(db.commitImageVector(task.imageId, if (task.recordId == 1L) query else other))
                }
                val filter = SearchFilter(platforms = setOf("demo"))
                val hits = kotlinx.coroutines.runBlocking { db.searchImageRecords(index, query, filter, 2) }
                assertEquals(listOf(1L, 1L, 2L), hits.map { it.first.recordId })
            }
        }
    }

    @Test fun concurrentFilteredSearchesDoNotExhaustThreadSlots() {
        val file = File(tmp.root, "concurrent.usearch")
        VectorIndexStore(file, dimensions = 16L).use { index ->
            val changes = (1L..64L).map { id ->
                val vec = FloatArray(16).also { it[(id % 16).toInt()] = 1f }
                val key = if (id % 2L == 0L) VectorIndexStore.imageKey(id) else id
                VectorChange(key, vec)
            }
            index.applyChanges(changes)
            val query = FloatArray(16).also { it[0] = 1f }
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val threads = (0 until 8).map { worker ->
                Thread {
                    runCatching {
                        repeat(100) { iter ->
                            if ((worker + iter) % 2 == 0) {
                                assertTrue(index.searchTextTopK(query, limit = 5).isNotEmpty())
                            } else {
                                assertTrue(index.searchImageTopK(query, limit = 5).isNotEmpty())
                            }
                        }
                    }.onFailure(errors::add)
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            assertTrue("Unexpected errors: $errors", errors.isEmpty())
            assertFalse(index.applyChanges(listOf(VectorChange(99999L, null))) > 0)
        }
    }

    @Test fun saveFailureThrowsJavaExceptionWithoutAbort() {
        val dir = File(tmp.root, "readonly_dir").apply { mkdirs() }
        // Saving directly over an existing directory path forces nativeSave to fail.
        val indexFile = File(tmp.root, "save_ok.usearch")
        VectorIndexStore(indexFile, dimensions = 16L).use { index ->
            index.applyChanges(listOf(VectorChange(1L, FloatArray(16).also { it[0] = 1f })))
            val field = VectorIndexStore::class.java.getDeclaredField("nativePtr").apply { isAccessible = true }
            val ptr = field.getLong(index)
            assertThrows(IllegalStateException::class.java) {
                UsearchNative.nativeSave(ptr, dir.absolutePath)
            }
        }
    }
}
