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
                    db.searchPages(SearchFilter(platforms = setOf("demo")),
                        listOf(SearchFtsStore.KeySource.IMAGE), 1, VectorHit::similarity) {
                        index.searchImageInKeys(query, it, 1)
                    }
                }
                assertEquals(ids.last(), hits.single().id)
                assertEquals(1f, hits.single().similarity, 0.001f)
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
