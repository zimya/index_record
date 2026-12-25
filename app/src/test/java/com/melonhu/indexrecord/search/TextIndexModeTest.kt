package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.search.TextIndexMode.FAST
import com.melonhu.indexrecord.search.TextIndexMode.QUALITY
import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticBackendMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextIndexModeTest {
    @get:Rule val folder = TemporaryFolder()
    private val item = RecordTextInput(1, "", "", "雪山", listOf("https://example.org/a"), platform = "zhihu")
    private val zhihu = SearchFilter(platforms = setOf("zhihu"))

    private fun SearchFtsStore.prepare(item: RecordTextInput, mode: TextIndexMode): Long {
        val hash = nextTextPage(Long.MAX_VALUE, 10, mode).getValue(item.recordId)
        val doc = TextIndexDocument(item.recordId, hash, item.title, item.bodyText)
        return prepareTextPage(listOf(doc), mode).single().chunkId
    }

    private fun SearchFtsStore.save(id: Long, mode: TextIndexMode, vec: FloatArray?) =
        commitTextVectors(listOf(TextIndexResult(id, vec)), mode)

    @Test
    fun cpuVisionYieldsOnlyWhileFastTextOrOcrIsWorking() {
        val cpu = SemanticBackendMode.CPU_ONLY
        val auto = SemanticBackendMode.AUTO
        assertTrue(deferCpuVision(FAST, cpu, EmbeddingModelManager.BACKEND_UNINITIALIZED, true, false))
        assertTrue(deferCpuVision(FAST, auto, EmbeddingModelManager.BACKEND_CPU, false, true))
        assertFalse(deferCpuVision(FAST, auto, EmbeddingModelManager.BACKEND_GPU, true, true))
        assertFalse(deferCpuVision(FAST, cpu, EmbeddingModelManager.BACKEND_CPU, false, false))
        assertFalse(deferCpuVision(QUALITY, cpu, EmbeddingModelManager.BACKEND_CPU, true, true))
    }

    @Test
    fun rollbackInMiddleOfBatchLeavesAllStatementsAndProgressReusable() {
        SearchFtsStore(":memory:").use { db ->
            val docs = (1L..32L).map { item.copy(recordId = it, bodyText = "樱花$it") }
            db.upsertRecordsLight(docs)
            val page = db.nextTextPage(Long.MAX_VALUE, 32, FAST)
            val tasks = db.prepareTextPage(docs.map {
                TextIndexDocument(it.recordId, page.getValue(it.recordId), it.title, it.bodyText)
            }, FAST)
            val batch = tasks.mapIndexed { i, task ->
                TextIndexResult(task.chunkId, FloatArray(512) { i.toFloat() })
            }
            assertEquals(32, batch.size)
            assertThrows(IllegalArgumentException::class.java) {
                db.commitTextVectors(batch.dropLast(1) + batch.last().copy(vector = FloatArray(768)), FAST)
            }
            assertEquals(32, db.getIndexingCounts(FAST).pendingText)
            assertTrue(db.pendingVectorChanges(FAST).isEmpty())
            db.commitTextVectors(batch, FAST)
            assertEquals(32, db.getIndexingCounts(FAST).doneText)
            assertEquals(32, db.getIndexingCounts(QUALITY).pendingText)
            assertEquals(32, db.pendingVectorChanges(FAST).size)
            db.clearAll()
            db.upsertRecordsLight(docs)
            assertEquals(32, db.getIndexingCounts(FAST).pendingText)
            assertTrue(db.commitTextVectors(batch, FAST).isEmpty())
            assertEquals(32, db.searchTextExact("樱花").size)
        }
    }

    @Test
    fun fastTextWorksWithoutGemmaAndDoesNotBypassChargingWifiOrPause() {
        val old = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.CHARGING_ONLY,
            imageAutoIndexMode = ImageAutoIndexMode.WIFI_ONLY,
            pendingTextCount = 12, totalTextCount = 16, doneTextCount = 4,
            pendingImageVecCount = 4, totalImageVecCount = 4
        )
        assertEquals(QUALITY, old.textMode)
        assertEquals(0, old.pendingTotalCount)
        val fast = old.copy(textMode = FAST)
        assertTrue(fast.isTextModelReady)
        assertFalse(fast.isModelReady)
        assertTrue(fast.isSemanticWaitingForPolicy)
        assertEquals(12, fast.pendingTotalCount)
        assertEquals(25f, fast.overallProgressPercent, 0f)
        val charging = fast.copy(isCharging = true)
        assertTrue(charging.canRunSemanticNow)
        assertFalse(charging.canRunImageNow)
        assertFalse(charging.copy(isPaused = true).canRunSemanticNow)
        val both = charging.copy(modelDownloadState = ModelDownloadState(status = ModelDownloadStatus.READY))
        assertEquals(16, both.pendingTotalCount)
        assertFalse(both.isWaitingForTextBeforeImageVec)
        assertTrue(both.copy(textMode = QUALITY).isWaitingForTextBeforeImageVec)
    }

    @Test
    fun collidingChunkIdsResolveOnlyInTheirOwnIndexAndJournalAfterRestart() {
        val path = folder.newFile().path
        val other = item.copy(recordId = 2, bodyText = "苹果", platform = "douban")
        val fast = FloatArray(512) { it.toFloat() }
        val quality = FloatArray(768) { it.toFloat() }
        val id: Long
        SearchFtsStore(path).use { db ->
            db.upsertRecordsLight(listOf(item, other))
            id = db.prepare(item, FAST)
            assertEquals(id, db.prepare(other, QUALITY))
            assertThrows(IllegalArgumentException::class.java) { db.save(id, FAST, quality) }
            assertEquals(2, db.getIndexingCounts(FAST).pendingText)
            db.save(id, FAST, fast)
            db.save(id, QUALITY, quality)
        }
        SearchFtsStore(path).use { db ->
            assertEquals(listOf(2L), db.nextPendingTextRecordIds(10, FAST))
            assertEquals(listOf(1L), db.nextPendingTextRecordIds(10, QUALITY))
            assertEquals(1L, db.getTextChunkInfoByIds(listOf(id), FAST).getValue(id).recordId)
            assertEquals(2L, db.getTextChunkInfoByIds(listOf(id), QUALITY).getValue(id).recordId)
            val key = VectorIndexStore.textChunkKey(id)
            assertArrayEquals(longArrayOf(key), db.fastTextKeyPage(zhihu, 0, 10))
            assertTrue(db.getMatchingTextVectorKeys(zhihu).isEmpty())
            assertArrayEquals(fast, db.pendingVectorChanges(FAST).single().vector, 0f)
            db.clearVectorChanges(FAST)
            assertArrayEquals(quality, db.pendingVectorChanges(QUALITY).single { it.key == key }.vector, 0f)
            db.clearAll()
            for (mode in TextIndexMode.entries) {
                assertEquals(0, db.getIndexingCounts(mode).totalText)
                assertTrue(db.pendingVectorChanges(mode).isEmpty())
            }
        }
    }

    @Test
    fun fastPagesFindOlderMatchesAndPersistDistinctVectorsWithinTheSameBatch() {
        SearchFtsStore(":memory:").use { db ->
            val docs = (1L..5L).map { item.copy(recordId = it, captureTime = 10 - it) }
            db.upsertRecordsLight(docs)
            val batch = docs.map { doc ->
                TextIndexResult(db.prepare(doc, FAST), FloatArray(512) { doc.recordId.toFloat() })
            }
            db.commitTextVectors(batch, FAST)
            val first = db.fastTextKeyPage(zhihu, 0, 3)
            val second = db.fastTextKeyPage(zhihu, VectorIndexStore.extractId(first.last()), 3)
            assertEquals(batch.map { it.chunkId }, (first + second).map(VectorIndexStore::extractId))
            val before = db.fastTextKeyPage(SearchFilter(endMillis = 5), 0, 3)
            assertEquals(batch.last().chunkId, VectorIndexStore.extractId(before.single()))
            val delta = db.pendingVectorChanges(FAST).associateBy { VectorIndexStore.extractId(it.key) }
            for (row in batch) assertArrayEquals(row.vector, delta.getValue(row.chunkId).vector, 0f)
        }
    }

    @Test
    fun retryAndLateCompletionsStayInTheCapturedModeAndEditsExpireBoth() {
        SearchFtsStore(":memory:").use { db ->
            db.upsertRecordLight(item)
            val image = db.nextPendingDownloadOrOcrImages(1).single()
            db.markImageDownloaded(image.imageId, IndexStatus.DONE)
            db.markImageOcrResult(image.imageId, item.recordId, "咖啡", IndexStatus.DONE)
            val ids = TextIndexMode.entries.associateWith { db.prepare(item, it) }
            for ((mode, id) in ids) db.save(id, mode, null)
            db.resetFailedToPending(FAST)
            assertEquals(1, db.getIndexingCounts(QUALITY).failedText)
            assertEquals(1, db.getIndexingCounts(FAST).pendingText)
            db.resetFailedToPending(QUALITY)
            for ((mode, id) in ids) db.save(id, mode, FloatArray(mode.dimensions.toInt()))
            db.upsertRecordLight(item.copy(captureTime = 10))
            for (mode in ids.keys) assertEquals(1, db.getIndexingCounts(mode).doneText)
            val changes = db.upsertRecordsLight(listOf(item.copy(bodyText = "变更")))
            for ((mode, id) in ids) {
                val key = VectorIndexStore.textChunkKey(id)
                assertTrue(VectorChange(key, null, mode) in changes)
                assertTrue(db.save(id, mode, FloatArray(mode.dimensions.toInt())).isEmpty())
                assertTrue(db.pendingVectorChanges(mode).all { it.vector == null })
                val counts = db.getIndexingCounts(mode)
                assertEquals(1, counts.pendingText)
                assertEquals(1, counts.doneOcr)
            }
            assertEquals(1L, db.searchOcrExact("咖啡").single().recordId)
            assertEquals(1L, db.searchTextExact("变更").single().recordId)
        }
    }
}
