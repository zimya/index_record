package com.melonhu.indexrecord.search

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.res.AssetManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.sqrt

/** Bound attention/padding cost even when a page mixes comments with long articles. */
internal fun bgeBatches(inputs: List<IntArray>): List<List<Int>> {
    val batches = ArrayList<MutableList<Int>>()
    for (i in inputs.indices.sortedByDescending { inputs[it].size }) {
        val batch = batches.lastOrNull()
        if (batch == null || batch.size >= 8 ||
            (batch.size + 1) * inputs[batch.first()].size > BgeTokenizer.MAX_TOKENS ||
            inputs[batch.first()].size > inputs[i].size * 3 / 2
        ) {
            batches.add(arrayListOf(i))
        } else {
            batch.add(i)
        }
    }
    return batches
}

internal class FastTextEncoder(
    private val assets: AssetManager,
    private val enabled: () -> Boolean
) {
    private val tokenizer by lazy { BgeTokenizer.read(assets.open("bge/vocab.txt").bufferedReader()) }
    private val mutex = Mutex()
    private var runner: Runner? = null

    private fun openIfNeeded(): Runner? {
        if (!enabled()) return null
        return runner ?: openRunner().also { runner = it }
    }

    // Share one native session and its buffers. A query can enter between indexing batches.
    private suspend fun infer(tokens: List<IntArray>) = mutex.withLock {
        // A mode change may release the model between two microbatches.
        openIfNeeded()?.run(tokens)
    }

    suspend fun embedQuery(text: String): FloatArray? = withContext(Dispatchers.Default) {
        infer(listOf(tokenizer.query(text)))?.single()
    }

    suspend fun embedDocuments(inputs: List<DocumentInput>): List<FloatArray?>? = withContext(Dispatchers.Default) {
        val tokenizer = tokenizer // fail the session, not every document, if assets cannot open
        val valid = ArrayList<Int>(inputs.size)
        val tokens = inputs.mapIndexedNotNull { index, input ->
            try {
                tokenizer.document(input).also { valid.add(index) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "BGE tokenization failed for one chunk", e)
                null
            }
        }
        val result = arrayOfNulls<FloatArray>(inputs.size)
        for (indices in bgeBatches(tokens)) {
            val vectors = mutex.withLock {
                val engine = openIfNeeded() ?: return@withLock null
                try {
                    engine.run(indices.map { tokens[it] })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (indices.size == 1) {
                        Log.w(TAG, "BGE inference failed for single chunk", e)
                        listOf(null)
                    } else {
                        Log.w(TAG, "BGE batch inference failed, retrying individually", e)
                        indices.map { i ->
                            try {
                                engine.run(listOf(tokens[i])).single()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (se: Exception) {
                                Log.w(TAG, "BGE inference failed for chunk", se)
                                null
                            }
                        }
                    }
                }
            } ?: return@withContext null
            indices.forEachIndexed { n, i -> result[valid[i]] = vectors[n] }
        }
        result.asList()
    }

    suspend fun release() = mutex.withLock {
        runner?.close()
        runner = null
    }

    private fun openRunner(): Runner = assets.openFd("bge/bge.onnx").use { fd ->
        FileInputStream(fd.fileDescriptor).channel.use { channel ->
            val model = channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.length)
            // Leave CPU time for ML Kit, SQLite and HNSW on smaller devices.
            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
            Runner(model, threads)
        }
    }

    internal class Runner(model: ByteBuffer, threads: Int) : AutoCloseable {
        private val env = OrtEnvironment.getEnvironment()
        private val session = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(threads)
            options.setInterOpNumThreads(1)
            env.createSession(model, options)
        }

        private fun buffer(bytes: Int) = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        private val ids = buffer(BgeTokenizer.MAX_TOKENS * Long.SIZE_BYTES).asLongBuffer()
        private val masks = buffer(ids.capacity() * Long.SIZE_BYTES).asLongBuffer()
        private val types = buffer(ids.capacity() * Long.SIZE_BYTES).asLongBuffer()
        private val hidden = buffer(ids.capacity() * DIM * Float.SIZE_BYTES).asFloatBuffer()

        fun run(rows: List<IntArray>): List<FloatArray> {
            val width = rows.maxOf { it.size }
            val count = width * rows.size
            ids.clear()
            masks.clear()
            types.clear().limit(count)
            hidden.clear().limit(count * DIM)
            for (row in rows) {
                for (id in row) {
                    ids.put(id.toLong())
                    masks.put(1L)
                }
                repeat(width - row.size) {
                    ids.put(0L)
                    masks.put(0L)
                }
            }
            ids.flip()
            masks.flip()
            val shape = longArrayOf(rows.size.toLong(), width.toLong())
            // Pin the output to avoid copying the full token matrix into a Java array.
            OnnxTensor.createTensor(env, ids, shape).use { x ->
                OnnxTensor.createTensor(env, masks, shape).use { mask ->
                    OnnxTensor.createTensor(env, types, shape).use { segments ->
                        OnnxTensor.createTensor(env, hidden, shape + DIM.toLong()).use { output ->
                            val inputs = mapOf("input_ids" to x, "attention_mask" to mask, "token_type_ids" to segments)
                            session.run(inputs, mapOf("last_hidden_state" to output)).close()
                        }
                    }
                }
            }
            return rows.indices.map { row ->
                val cls = FloatArray(DIM)
                hidden.position(row * width * DIM)
                hidden.get(cls)
                var sum = 0f
                for (f in cls) sum += f * f
                check(sum.isFinite() && sum > 0f) { "Invalid BGE embedding" }
                val inv = 1f / sqrt(sum)
                for (i in cls.indices) cls[i] *= inv
                cls
            }
        }

        override fun close() = session.close()
    }

    companion object {
        private const val TAG = "FastTextEncoder"
        const val DIM = 512
    }
}
