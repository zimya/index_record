package com.melonhu.indexrecord.search

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexPipelineTest {
    private val first = FloatArray(768) { 1f }
    private val second = FloatArray(768) { 2f }

    @Test
    fun batchReusesOnlyExactInputsAndPreservesOrderAcrossPages() = runBlocking {
        val a = DocumentInput("one", "body")
        val b = DocumentInput("two", "body")
        val seen = ArrayList<DocumentInput>()
        val written = ArrayList<TextIndexResult>()
        runTextPipeline(
            batchSize = 4,
            allowed = { true },
            nextPage = { before -> when (before) {
                Long.MAX_VALUE -> linkedMapOf(4L to "", 3L to "", 2L to "")
                2L -> mapOf(1L to "")
                else -> emptyMap()
            } },
            prepare = { page -> page.keys.map { TextIndexTask(it, if (it == 3L) b else a) } },
            infer = { batch ->
                seen.addAll(batch)
                batch.map { if (it == a) first else second }
            },
            persist = { written.addAll(it) }
        )
        assertEquals(listOf(a, b), seen)
        assertEquals(listOf(4L, 3L, 2L, 1L), written.map { it.chunkId })
        assertEquals(listOf(first, second, first, first), written.map { it.vector })
    }

    @Test
    fun pauseCommitsCompletedBatchAndLeavesPrefetchedWorkPending() = runBlocking {
        var allowed = true
        val written = ArrayList<Long>()
        runTextPipeline(
            batchSize = 2,
            allowed = { allowed },
            nextPage = { before -> if (before > 1) mapOf(1L to "") else emptyMap() },
            prepare = { (1L..12L).map { TextIndexTask(it, DocumentInput("", "$it")) } },
            infer = { batch ->
                allowed = false
                batch.map { first }
            },
            persist = { batch -> written.addAll(batch.map { it.chunkId }) }
        )
        assertEquals(listOf(1L, 2L), written)
    }

    @Test
    fun malformedBatchRetriesIndividuallyAndOnlyInvalidVectorsAreRetried() = runBlocking {
        val inputs = listOf(DocumentInput("", "a"), DocumentInput("", "b"))
        val singles = ArrayList<DocumentInput>()
        val truncated = resolveDocumentBatch(inputs, { listOf(second) }) {
            singles.add(it)
            if (it == inputs.first()) first else second
        }
        assertEquals(inputs, singles)
        assertEquals(listOf(first, second), truncated)
        singles.clear()
        val partial = resolveDocumentBatch(inputs, { listOf(first, FloatArray(0)) }) {
            singles.add(it)
            FloatArray(1)
        }
        assertEquals(listOf(inputs.last()), singles)
        assertEquals(listOf(first, null), partial)
    }

    @Test
    fun modeSwitchDuringInferenceDoesNotMarkUnfinishedRowsAsFailed() = runBlocking {
        var active = true
        runTextPipeline(
            batchSize = 16,
            allowed = { active },
            nextPage = { before -> if (before > 1) mapOf(1L to "") else emptyMap() },
            prepare = { listOf(TextIndexTask(1L, DocumentInput("", "pending"))) },
            infer = { active = false; null },
            persist = { error("A cancelled inference must stay pending") }
        )
        assertTrue(!active)
    }

    @Test
    fun concurrentCopiesShareInferenceButFailedResultsCanRetry() = runBlocking {
        val cache = ImageInferenceCache<String>(2)
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            cache.getOrCompute("photo") { release.await(); "text" }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            cache.getOrCompute("photo") { error("Duplicate inference") }
        }
        release.complete(Unit)
        assertEquals("text", first.await())
        assertEquals("text", second.await())
        assertEquals(null, cache.getOrCompute("error") { null })
        assertEquals("ok", cache.getOrCompute("error") { "ok" })
        assertEquals("text", cache.getOrCompute("photo") { error("Cache miss") })
        cache.getOrCompute("third") { "third" }
        assertEquals("retry", cache.getOrCompute("error") { "retry" })
        cache.clear()
        assertEquals("new", cache.getOrCompute("third") { "new" })
    }

    @Test
    fun ocrRaisesResolutionOnlyForLongScreenshots() {
        assertEquals(1024, ocrLongSide(1080, 1920))
        assertEquals(1024, ocrLongSide(3024, 4032))
        assertEquals(1536, ocrLongSide(1080, 3840))
        assertEquals(2048, ocrLongSide(1080, 5760))
        assertEquals(2048, ocrLongSide(5760, 1080))
    }

    @Test
    fun slowDownloadDoesNotBlockRefillAndDuplicateUrlsShareWork() = runBlocking {
        val releaseFirst = CompletableDeferred<Unit>()
        val tasks = (1L..20L).associateWith { id ->
            PendingImageTask(id, id, if (id == 3L) "2" else "$id", 0, 0, 0)
        }.toMutableMap()
        val completed = mutableListOf<Long>()
        val batches = mutableListOf<List<Long>>()
        withTimeout(5000) {
            runImagePipeline(6, { true }, { tasks.values.take(it) }) { group ->
                batches.add(group.map { it.imageId })
                val id = group.first().imageId
                if (id == 1L) releaseFirst.await()
                if (id == 12L) releaseFirst.complete(Unit)
                group.forEach {
                    check(tasks.remove(it.imageId) != null)
                    completed.add(it.imageId)
                }
            }
        }
        assertTrue(completed.indexOf(12L) < completed.indexOf(1L))
        assertTrue(listOf(2L, 3L) in batches)
        assertEquals((1L..20L).toList(), completed.sorted())
    }

    @Test
    fun cancelledInferenceProducerLetsWaiterRetryAndPipelineNeverDeadlocks() = runBlocking {
        val cache = ImageInferenceCache<String>(4)
        val started = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            cache.getOrCompute("shared") {
                started.complete(Unit)
                CompletableDeferred<String>().await()
            }
        }
        started.await()
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            cache.getOrCompute("shared") { "recovered" }
        }
        first.cancel()
        assertEquals("recovered", withTimeout(3000) { waiter.await() })
        assertEquals("recovered", cache.getIfCompleted("shared"))

        val tasks = mutableListOf(PendingImageTask(1L, 1L, "u1", 0, 0, 0), PendingImageTask(2L, 2L, "u2", 0, 0, 0))
        val done = mutableListOf<Long>()
        withTimeout(3000) {
            runImagePipeline(2, { true }, { tasks.take(it) }) { group ->
                val id = group.first().imageId
                tasks.removeAll { it.imageId == id }
                if (id == 1L) throw CancellationException("child cancelled")
                done.add(id)
            }
        }
        assertEquals(listOf(2L), done)
    }
}
