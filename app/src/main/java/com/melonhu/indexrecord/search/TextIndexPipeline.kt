package com.melonhu.indexrecord.search

import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.util.LinkedHashMap

internal data class TextIndexDocument(
    val recordId: Long,
    val expectedHash: String,
    val title: String,
    val body: String,
    val chunks: List<TextChunk> = TextChunker.chunk(body)
) {
    fun textFor(chunk: PendingTextChunk): String {
        val current = chunks.getOrNull(chunk.chunkIndex)
        if (current != null && current.charStart == chunk.charStart && current.charEnd == chunk.charEnd) {
            return current.text.trim()
        }
        // Preserve offsets for a partially indexed document from an earlier version.
        val start = chunk.charStart.coerceIn(0, body.length)
        val end = chunk.charEnd.coerceIn(start, body.length)
        return body.substring(start, end).trim().take(TextChunker.CHUNK_SIZE)
    }
}

internal data class DocumentInput(val title: String, val text: String) {
    companion object {
        const val MAX_TITLE_CHARS = 120
    }
}

internal data class TextIndexTask(val chunkId: Long, val input: DocumentInput)
internal data class TextIndexResult(val chunkId: Long, val vector: FloatArray?)

/**
 * Preparation, model inference and HNSW insertion can work on separate
 * batches. Keep only one batch between stages and drain inferred results on pause.
 */
internal suspend fun runTextPipeline(
    batchSize: Int,
    allowed: () -> Boolean,
    nextPage: (before: Long) -> Map<Long, String>,
    prepare: (Map<Long, String>) -> List<TextIndexTask>,
    infer: suspend (List<DocumentInput>) -> List<FloatArray?>?,
    persist: (List<TextIndexResult>) -> Unit
) {
    // Bound prompt retention across pages, including repeated short comments.
    val recent = object : LinkedHashMap<DocumentInput, FloatArray>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DocumentInput, FloatArray>?) = size > 512
    }
    flow {
        var before = Long.MAX_VALUE
        while (allowed()) {
            val page = nextPage(before)
            if (page.isEmpty()) break
            before = page.keys.last()
            for (batch in prepare(page).chunked(batchSize)) {
                if (!allowed()) return@flow
                emit(batch)
            }
        }
    }.buffer(1).map { batch ->
        if (!allowed()) return@map emptyList()
        val inputs = batch.map { it.input }.distinct()
        val missing = inputs.filter { recent[it] == null }
        if (missing.isNotEmpty()) {
            // A cancelled mode leaves this entire batch pending. Individual nulls are failures.
            val vectors = infer(missing) ?: return@map emptyList()
            for ((i, input) in missing.withIndex()) {
                vectors[i]?.let { recent[input] = it }
            }
        }
        batch.map { TextIndexResult(it.chunkId, recent[it.input]) }
    }.buffer(1).collect { results ->
        if (results.isNotEmpty()) persist(results)
    }
}

/** Never guess which input a truncated native batch response belongs to. */
internal suspend fun resolveDocumentBatch(
    inputs: List<DocumentInput>,
    batch: suspend (List<DocumentInput>) -> List<FloatArray>?,
    single: suspend (DocumentInput) -> FloatArray?
): List<FloatArray?> {
    val vectors = if (inputs.size > 1) batch(inputs)?.takeIf { it.size == inputs.size } else null
    return inputs.mapIndexed { i, input ->
        vectors?.get(i)?.takeIf { it.size.toLong() == VectorIndexStore.DEFAULT_DIMENSIONS }
            ?: single(input)?.takeIf { it.size.toLong() == VectorIndexStore.DEFAULT_DIMENSIONS }
    }
}
