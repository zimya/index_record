package com.melonhu.indexrecord.search

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal data class VectorChange(
    val key: Long,
    val vector: FloatArray?,
    val mode: TextIndexMode = TextIndexMode.QUALITY
)

internal data class VectorHit(
    val id: Long,
    val similarity: Float
)

internal data class TextVectorHit(
    val id: Long,
    val isChunk: Boolean,
    val similarity: Float
)

internal class VectorIndexStore(
    private val indexFile: File,
    private val dimensions: Long = DEFAULT_DIMENSIONS,
    private val expansionAdd: Long = DEFAULT_EXPANSION_ADD,
    private val metric: String = "cos"
) : AutoCloseable {

    private val rwLock = ReentrantReadWriteLock()
    private val searchLock = Any()
    private var nativePtr: Long = 0L
    private var dirty: Boolean = false

    init {
        indexFile.parentFile?.mkdirs()
        if (UsearchNative.available) nativePtr = openOrCreate()
    }

    private fun openOrCreate(): Long {
        if (indexFile.exists() && indexFile.length() > 0L) {
            val loaded = runCatching {
                UsearchNative.nativeOpen(
                    path = indexFile.absolutePath,
                    viewOnly = false,
                    expansionAdd = expansionAdd,
                    expansionSearch = DEFAULT_EXPANSION_SEARCH
                )
            }.getOrNull()
            if (loaded != null && loaded != 0L) {
                if (UsearchNative.nativeDimensions(loaded) != dimensions) {
                    UsearchNative.nativeDestroy(loaded)
                    return createIndex()
                }
                return loaded
            }
        }
        return createIndex()
    }

    private fun createIndex() = UsearchNative.nativeCreate(
        dimensions = dimensions,
        metric = metric,
        quantization = "f16",
        capacity = 1024L,
        connectivity = DEFAULT_CONNECTIVITY,
        expansionAdd = expansionAdd,
        expansionSearch = DEFAULT_EXPANSION_SEARCH
    )

    fun contains(key: Long) = rwLock.read {
        nativePtr != 0L && UsearchNative.nativeContains(nativePtr, key)
    }

    fun size(): Long = rwLock.read {
        if (nativePtr == 0L) 0L else UsearchNative.nativeSize(nativePtr)
    }

    fun applyChanges(changes: List<VectorChange>): Int {
        if (!UsearchNative.available || changes.isEmpty()) return 0
        return rwLock.write {
            ensureOpen()
            var applied = 0
            for ((key, vector) in changes) {
                // Chunk and image keys are never reused. Replay after a crash between
                // renaming the snapshot and clearing its journal must be idempotent.
                val exists = UsearchNative.nativeContains(nativePtr, key)
                if (vector == null) {
                    if (!exists) continue
                    check(UsearchNative.nativeRemove(nativePtr, key))
                } else {
                    if (exists) continue
                    require(vector.size.toLong() == dimensions)
                    UsearchNative.nativeAdd(nativePtr, key, vector)
                }
                dirty = true
                applied++
            }
            applied
        }
    }

    fun searchTextTopK(queryVector: FloatArray, limit: Int = 40): List<TextVectorHit> {
        if (limit <= 0 || queryVector.size.toLong() != dimensions) return emptyList()
        return rwLock.read {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) {
                return@read emptyList()
            }
            val outKeys = LongArray(limit)
            val outDistances = FloatArray(limit)
            val count = synchronized(searchLock) {
                UsearchNative.nativeSearchFiltered(
                    ptr = nativePtr,
                    query = queryVector,
                    limit = limit,
                    keyMask = IMAGE_KEY_FLAG,
                    expectedValue = 0L,
                    outKeys = outKeys,
                    outDistances = outDistances
                )
            }
            collectTextHits(count, outKeys, outDistances)
        }
    }

    fun searchImageTopK(queryVector: FloatArray, limit: Int = 40): List<VectorHit> =
        searchByModality(queryVector, limit, expectedFlag = IMAGE_KEY_FLAG)

    fun searchTextInKeys(queryVector: FloatArray, candidateVectorKeys: LongArray, limit: Int = 40): List<TextVectorHit> {
        if (limit <= 0 || candidateVectorKeys.isEmpty() || queryVector.size.toLong() != dimensions) return emptyList()
        return rwLock.read {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) return@read emptyList()
            val countToFetch = minOf(limit, candidateVectorKeys.size)
            val outKeys = LongArray(countToFetch)
            val outDistances = FloatArray(countToFetch)
            val count = UsearchNative.nativeSearchInKeys(
                ptr = nativePtr,
                query = queryVector,
                candidateKeys = candidateVectorKeys,
                limit = countToFetch,
                outKeys = outKeys,
                outDistances = outDistances
            )
            collectTextHits(count, outKeys, outDistances)
        }
    }

    private fun collectTextHits(
        count: Int,
        outKeys: LongArray,
        outDistances: FloatArray
    ): List<TextVectorHit> {
        val hits = ArrayList<TextVectorHit>(count)
        for (i in 0 until count) {
            val rawKey = outKeys[i]
            val similarity = (1f - outDistances[i]).coerceIn(-1f, 1f)
            hits.add(
                TextVectorHit(
                    id = extractId(rawKey),
                    isChunk = isTextChunkKey(rawKey),
                    similarity = similarity
                )
            )
        }
        return hits
    }

    fun searchImageInKeys(queryVector: FloatArray, candidateImageIds: LongArray, limit: Int = 40): List<VectorHit> {
        if (limit <= 0 || candidateImageIds.isEmpty() || queryVector.size.toLong() != dimensions) return emptyList()
        val maskedKeys = LongArray(candidateImageIds.size) { i -> imageKey(candidateImageIds[i]) }
        return rwLock.read {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) return@read emptyList()
            val countToFetch = minOf(limit, candidateImageIds.size)
            val outKeys = LongArray(countToFetch)
            val outDistances = FloatArray(countToFetch)
            val count = UsearchNative.nativeSearchInKeys(
                ptr = nativePtr,
                query = queryVector,
                candidateKeys = maskedKeys,
                limit = countToFetch,
                outKeys = outKeys,
                outDistances = outDistances
            )
            val hits = ArrayList<VectorHit>(count)
            for (i in 0 until count) {
                val id = extractId(outKeys[i])
                val similarity = (1f - outDistances[i]).coerceIn(-1f, 1f)
                hits.add(VectorHit(id = id, similarity = similarity))
            }
            hits
        }
    }

    private fun searchByModality(
        queryVector: FloatArray,
        limit: Int,
        expectedFlag: Long
    ): List<VectorHit> {
        if (limit <= 0 || queryVector.size.toLong() != dimensions) return emptyList()
        return rwLock.read {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) {
                return@read emptyList()
            }
            val outKeys = LongArray(limit)
            val outDistances = FloatArray(limit)
            val count = synchronized(searchLock) {
                UsearchNative.nativeSearchFiltered(
                    ptr = nativePtr,
                    query = queryVector,
                    limit = limit,
                    keyMask = IMAGE_KEY_FLAG,
                    expectedValue = expectedFlag,
                    outKeys = outKeys,
                    outDistances = outDistances
                )
            }
            val hits = ArrayList<VectorHit>(count)
            for (i in 0 until count) {
                val id = extractId(outKeys[i])
                val similarity = (1f - outDistances[i]).coerceIn(-1f, 1f)
                hits.add(VectorHit(id = id, similarity = similarity))
            }
            hits
        }
    }

    // Bump the model identifier when the embeddings, tokenizer or key layout change.
    fun snapshotSignature(mode: TextIndexMode): String = rwLock.read {
        val model = if (mode.isFast) "bge-small-zh-v1.5-b9837c19" else "embeddinggemma-v1"
        "$model-$dimensions:${indexFile.length()}:${indexFile.lastModified()}:${size()}"
    }

    fun flushIfDirty() {
        rwLock.write {
            if (!dirty || nativePtr == 0L) return
            val tmpFile = File(indexFile.parentFile, "${indexFile.name}.tmp")
            UsearchNative.nativeSave(nativePtr, tmpFile.absolutePath)
            Files.move(
                tmpFile.toPath(), indexFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
            dirty = false
        }
    }

    fun clear() {
        rwLock.write {
            if (nativePtr != 0L) {
                UsearchNative.nativeDestroy(nativePtr)
                nativePtr = 0L
            }
            if (indexFile.exists()) indexFile.delete()
            val tmpFile = File(indexFile.parentFile, "${indexFile.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()
            if (UsearchNative.available) nativePtr = createIndex()
            dirty = false
        }
    }

    private fun ensureOpen() {
        if (nativePtr == 0L) {
            if (UsearchNative.available) nativePtr = openOrCreate()
        }
    }

    override fun close() {
        rwLock.write {
            flushIfDirty()
            if (nativePtr != 0L) {
                UsearchNative.nativeDestroy(nativePtr)
                nativePtr = 0L
            }
        }
    }

    companion object {
        const val DEFAULT_DIMENSIONS = 768L
        const val DEFAULT_CONNECTIVITY = 16L
        const val DEFAULT_EXPANSION_ADD = 128L
        const val DEFAULT_EXPANSION_SEARCH = 64L
        const val FAST_INDEX_FILENAME = "record_bge_zh_v15_int8.usearch"
        const val VECTOR_INDEX_FILENAME = "record_vectors.usearch"
        private const val IMAGE_KEY_FLAG = 1L shl 62
        private const val TEXT_CHUNK_KEY_FLAG = 1L shl 61
        private const val KEY_FLAGS_MASK = IMAGE_KEY_FLAG or TEXT_CHUNK_KEY_FLAG

        fun textKey(recordId: Long): Long = recordId
        fun textChunkKey(chunkId: Long): Long = TEXT_CHUNK_KEY_FLAG or chunkId
        fun imageKey(imageId: Long): Long = IMAGE_KEY_FLAG or imageId
        fun isTextChunkKey(key: Long): Boolean = (key and TEXT_CHUNK_KEY_FLAG) != 0L
        fun extractId(key: Long): Long = key and KEY_FLAGS_MASK.inv()
    }
}
