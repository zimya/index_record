package com.melonhu.indexrecord.search

/**
 * Bind the SQL namespace to the model. The original store also holds all image vectors.
 * Pass a captured mode through every stage, including writes that finish after a switch.
 */
internal enum class TextIndexMode(
    val statusColumn: String,
    val chunks: String,
    val journal: String,
    val dimensions: Long,
    val minSimilarity: Float
) {
    QUALITY("text_vec_status", "text_chunk_index_state", "vector_delta", VectorIndexStore.DEFAULT_DIMENSIONS, 0.20f),
    FAST("bge_vec_status", "bge_chunks", "bge_delta", FastTextEncoder.DIM.toLong(), 0.46f);

    val isFast get() = this == FAST
}
