package com.melonhu.indexrecord.search

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IndexPersistenceTest {
    @get:Rule val folder = TemporaryFolder()
    private val record = RecordTextInput(1, "title", "", "body", listOf("https://test/a"))
    private val vector = FloatArray(768) { it / 768f }

    private fun SearchFtsStore.prepare(item: RecordTextInput): List<TextIndexTask> {
        val hash = nextTextPage(Long.MAX_VALUE, 1).getValue(item.recordId)
        return prepareTextPage(listOf(TextIndexDocument(item.recordId, hash, item.title, item.bodyText)))
    }

    @Test
    fun unflushedResultsSurviveRestartAndInvalidationReplacesJournalEntries() {
        val path = folder.newFile().path
        val chunkKey: Long
        val imageKey: Long
        SearchFtsStore(path).use { store ->
            store.upsertRecordLight(record)
            val task = store.prepare(record).single()
            chunkKey = VectorIndexStore.textChunkKey(task.chunkId)
            val image = store.nextPendingDownloadOrOcrImages(1).single()
            imageKey = VectorIndexStore.imageKey(image.imageId)
            assertTrue(store.nextPendingVectorImages(1).isEmpty())
            store.markImageDownloaded(image.imageId, IndexStatus.DONE)
            assertEquals(image.imageId, store.nextPendingVectorImages(1).single().imageId)
            store.commitImageVector(image.imageId, vector)
            store.commitTextVectors(listOf(TextIndexResult(task.chunkId, vector)))
        }
        SearchFtsStore(path).use { store ->
            val delta = store.pendingVectorChanges().associateBy { it.key }
            assertArrayEquals(vector, delta.getValue(chunkKey).vector, 0f)
            assertArrayEquals(vector, delta.getValue(imageKey).vector, 0f)
            assertEquals(1, store.getIndexingCounts().doneText)
            assertEquals(1, store.getIndexingCounts().doneImageVec)
            store.upsertRecordLight(record.copy(bodyText = "revised"))
            assertEquals(null, store.pendingVectorChanges().single { it.key == chunkKey }.vector)
            assertEquals(1, store.getIndexingCounts().pendingText)
            assertEquals(1, store.getIndexingCounts().totalImages)
            store.clearAll()
            assertTrue(store.pendingVectorChanges().isEmpty())
            assertEquals(0, store.getIndexingCounts().totalImages)
            assertEquals(0, store.getIndexingCounts().totalText)
        }
    }

    @Test
    fun stalePagesAndStaleInferenceCannotCompleteNewerRecord() {
        SearchFtsStore(":memory:").use { store ->
            store.upsertRecordLight(record)
            val original = store.nextTextPage(Long.MAX_VALUE, 1).getValue(1L)
            val stale = store.prepare(record).single()
            val revised = record.copy(bodyText = "second version")
            store.upsertRecordLight(revised)
            assertTrue(store.prepareTextPage(listOf(TextIndexDocument(1L, original, "old", "bad"))).isEmpty())
            val task = store.prepare(revised).single()
            assertTrue(store.commitTextVectors(listOf(TextIndexResult(stale.chunkId, vector))).isEmpty())
            assertEquals(1, store.getIndexingCounts().pendingText)
            assertEquals(revised.bodyText, task.input.text)
            assertThrows(IllegalArgumentException::class.java) {
                store.commitTextVectors(listOf(TextIndexResult(task.chunkId, FloatArray(2))))
            }
            assertEquals(1, store.getIndexingCounts().pendingText)
            assertTrue(store.pendingVectorChanges().none { it.vector != null })
            store.commitTextVectors(listOf(TextIndexResult(task.chunkId, vector)))
            assertEquals(1, store.getIndexingCounts().doneText)
        }
    }

    @Test
    fun redownloadAfterEvictionPreservesRecognizedTextAndCountsEachImageOnce() {
        SearchFtsStore(":memory:").use { db ->
            db.upsertRecordLight(record.copy(imageUrls = listOf("https://a", "https://b")))
            val (a, b) = db.nextPendingDownloadOrOcrImages(2)
            db.markImageDownloaded(a.imageId, IndexStatus.DONE)
            db.markImageOcrResult(a.imageId, a.recordId, "咖啡", IndexStatus.DONE)
            db.markImageDownloaded(b.imageId, IndexStatus.DONE)
            db.markImageDownloaded(a.imageId, IndexStatus.PENDING)
            val counts = db.getIndexingCounts()
            assertEquals(1, counts.pendingDownload)
            assertEquals(1, counts.pendingOcr)
            assertEquals(2, counts.pendingImages)
            assertTrue(db.nextPendingVectorImages(2).none { it.imageId == a.imageId })
            db.markImageDownloaded(a.imageId, IndexStatus.DONE)
            db.markImageOcrResult(b.imageId, b.recordId, null, IndexStatus.FAILED)
            assertEquals(1, db.getIndexingCounts().failedImages)
            assertEquals(0, db.getIndexingCounts().pendingImages)
            assertEquals(a.recordId, db.searchOcrExact("咖啡").single().recordId)
        }
    }

    @Test
    fun failedChunkDoesNotStrandPendingSiblingsAndRetrySkipsSuccesses() {
        SearchFtsStore(":memory:").use { store ->
            val article = record.copy(bodyText = "长".repeat(900))
            store.upsertRecordLight(article)
            val tasks = store.prepare(article)
            assertEquals(2, tasks.size)
            store.commitTextVectors(listOf(TextIndexResult(tasks[0].chunkId, null)))
            assertEquals(1, store.getIndexingCounts().pendingText)
            assertEquals(listOf(tasks[1]), store.prepare(article))
            store.commitTextVectors(listOf(TextIndexResult(tasks[1].chunkId, vector)))
            assertEquals(1, store.getIndexingCounts().failedText)
            store.resetFailedToPending()
            assertEquals(listOf(tasks[0]), store.prepare(article))
            store.commitTextVectors(listOf(TextIndexResult(tasks[0].chunkId, vector)))
            assertEquals(1, store.getIndexingCounts().doneText)
            store.clearVectorChanges()
            assertTrue(store.pendingVectorChanges().isEmpty())
        }
    }
}
