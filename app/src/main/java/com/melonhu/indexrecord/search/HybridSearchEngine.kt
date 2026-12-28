package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.search.SearchFtsStore.KeySource
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.bodyPlainText
import io.objectbox.BoxStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class SearchMatchSource {
    TEXT_EXACT,
    OCR_EXACT,
    TEXT_SEMANTIC,
    IMAGE_VISUAL
}

internal data class MatchedOcrItem(
    val imageUrl: String,
    val snippet: String
)

internal data class MatchedVisualItem(
    val imageUrl: String,
    val similarity: Float
)

internal data class SearchResultItem(
    val record: UniversalRecord,
    val rrfScore: Double,
    val sources: Set<SearchMatchSource>,
    val textExactSnippet: String? = null,
    val textSemanticSnippet: String? = null,
    val textSimilarity: Float? = null,
    val matchedOcrItems: List<MatchedOcrItem> = emptyList(),
    val matchedVisualItems: List<MatchedVisualItem> = emptyList()
) {
    val matchedOcrSnippet: String?
        get() = matchedOcrItems.firstOrNull()?.snippet
    val matchedOcrImageUrl: String?
        get() = matchedOcrItems.firstOrNull()?.imageUrl
    val matchedVisualImageUrl: String?
        get() = matchedVisualItems.firstOrNull()?.imageUrl
    val visualSimilarity: Float?
        get() = matchedVisualItems.firstOrNull()?.similarity
    val matchedImageUrl: String?
        get() = matchedVisualImageUrl ?: matchedOcrImageUrl
}

internal data class HybridSearchOutput(
    val query: String,
    val highlightTerms: List<String>,
    val results: List<SearchResultItem>,
    val usedVectorSearch: Boolean,
    val errorMessage: String? = null
)

internal object RrfFusion {
    const val DEFAULT_K = 60.0
    const val WEIGHT_TEXT_EXACT = 1.25
    const val WEIGHT_OCR_EXACT = 1.15
    const val WEIGHT_TEXT_SEMANTIC = 1.0
    const val WEIGHT_IMAGE_VISUAL = 1.0

    data class FusedCandidate(
        val recordId: Long,
        val score: Double,
        val sources: Set<SearchMatchSource>,
        val textSimilarity: Float? = null,
        val matchedOcrHits: List<MatchedOcrImage> = emptyList(),
        val matchedVisualHits: List<MatchedVisualItem> = emptyList()
    ) {
        val matchedOcrText: String?
            get() = matchedOcrHits.firstOrNull()?.ocrText
        val matchedOcrImageUrl: String?
            get() = matchedOcrHits.firstOrNull()?.imageUrl
        val matchedVisualImageUrl: String?
            get() = matchedVisualHits.firstOrNull()?.imageUrl
        val visualSimilarity: Float?
            get() = matchedVisualHits.firstOrNull()?.similarity
        val matchedImageUrl: String?
            get() = matchedVisualImageUrl ?: matchedOcrImageUrl
    }

    fun fuse(
        textExactRecordIds: List<Long>,
        ocrExactHits: List<OcrFtsHit>,
        textSemanticHits: List<VectorHit>,
        imageVisualHits: List<Pair<IndexedImageInfo, Float>>,
        k: Double = DEFAULT_K
    ): List<FusedCandidate> {
        class Accumulator(val recordId: Long) {
            var score: Double = 0.0
            val sources = linkedSetOf<SearchMatchSource>()
            var textSimilarity: Float? = null
            val ocrHits = ArrayList<MatchedOcrImage>()
            val visualHits = ArrayList<MatchedVisualItem>()
        }

        val byId = LinkedHashMap<Long, Accumulator>()
        fun acc(id: Long): Accumulator = byId.getOrPut(id) { Accumulator(id) }

        textExactRecordIds.forEachIndexed { idx, recordId ->
            val a = acc(recordId)
            a.score += WEIGHT_TEXT_EXACT / (k + idx + 1)
            a.sources.add(SearchMatchSource.TEXT_EXACT)
        }

        ocrExactHits.forEachIndexed { idx, hit ->
            val a = acc(hit.recordId)
            a.score += WEIGHT_OCR_EXACT / (k + idx + 1)
            a.sources.add(SearchMatchSource.OCR_EXACT)
            for (m in hit.matchedImages) {
                if (m.imageUrl.isNotBlank() || m.ocrText.isNotBlank()) {
                    if (a.ocrHits.none { it.imageUrl == m.imageUrl && it.ocrText == m.ocrText }) {
                        a.ocrHits.add(m)
                    }
                }
            }
        }

        val seenTextSem = HashSet<Long>()
        var textSemRank = 0
        for (hit in textSemanticHits) {
            val isFirst = seenTextSem.add(hit.id)
            if (isFirst) {
                textSemRank++
                val a = acc(hit.id)
                a.score += WEIGHT_TEXT_SEMANTIC / (k + textSemRank)
                a.sources.add(SearchMatchSource.TEXT_SEMANTIC)
                if (a.textSimilarity == null) {
                    a.textSimilarity = hit.similarity
                }
            }
        }

        val seenImgVis = HashSet<Long>()
        var imgVisRank = 0
        for ((info, similarity) in imageVisualHits) {
            val isFirstForRecord = seenImgVis.add(info.recordId)
            if (isFirstForRecord) {
                imgVisRank++
                val a = acc(info.recordId)
                a.score += WEIGHT_IMAGE_VISUAL / (k + imgVisRank)
                a.sources.add(SearchMatchSource.IMAGE_VISUAL)
            }
            if (info.imageUrl.isNotBlank()) {
                val a = acc(info.recordId)
                if (a.visualHits.none { it.imageUrl == info.imageUrl }) {
                    a.visualHits.add(MatchedVisualItem(info.imageUrl, similarity))
                }
            }
        }

        return byId.values
            .sortedByDescending { it.score }
            .map {
                FusedCandidate(
                    recordId = it.recordId,
                    score = it.score,
                    sources = it.sources,
                    textSimilarity = it.textSimilarity,
                    matchedOcrHits = it.ocrHits,
                    matchedVisualHits = it.visualHits
                )
            }
    }
}

// Keep the best hit per record across page boundaries. For images, also keep
// the original top K individual hits so the UI can show multiple matches.
private suspend fun <T> SearchFtsStore.searchPages(
    filter: SearchFilter, sources: List<KeySource>, limit: Int,
    key: (T) -> Long, score: (T) -> Float, search: (LongArray) -> List<T>
): List<T> {
    val images = KeySource.IMAGE in sources
    var best = emptyList<Pair<Long, T>>()
    for (source in sources) {
        var after = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val owners = HashMap<Long, Long>()
            val keys = keyPage(source, filter, after, 4096, owners)
            if (keys.isEmpty()) break
            val page = search(keys).map { owners.getValue(key(it)) to it }
            val seen = HashSet<Long>()
            best = (best + page).sortedByDescending { score(it.second) }.filterIndexed { rank, hit ->
                val first = seen.add(hit.first)
                seen.size <= limit && (first || (images && rank < limit))
            }
            if (keys.size < 4096) break
            after = VectorIndexStore.extractId(keys.last())
        }
    }
    return best.map { it.second }
}

// Increase approximate recall only when the entire window met the threshold
// but repeated hits crowded out other records. Never scan the full archive here.
private suspend fun <T, R> expandTopK(
    initial: Int, max: Int, search: (Int) -> List<T>, aggregate: (List<T>) -> R, enough: (R) -> Boolean
): R {
    var k = initial
    while (true) {
        currentCoroutineContext().ensureActive()
        val hits = search(k)
        val result = aggregate(hits)
        if (hits.size < k || k >= max || enough(result)) return result
        k = minOf(k * 2, max)
    }
}

internal suspend fun SearchFtsStore.searchTextRecords(
    index: VectorIndexStore, query: FloatArray, mode: TextIndexMode, filter: SearchFilter, limit: Int
): HybridSearchEngine.AggregatedTextHits {
    fun aggregate(hits: List<TextVectorHit>): HybridSearchEngine.AggregatedTextHits {
        val chunks = getTextChunkInfoByIds(hits.filter { it.isChunk }.map { it.id }, mode)
        return HybridSearchEngine.aggregateTextHits(hits, chunks, limit)
    }
    if (!filter.hasMetadataFilter) {
        val result = expandTopK(limit * 4, minOf(8192, limit * TextChunker.MAX_CHUNKS_PER_RECORD),
            { k -> index.searchTextTopK(query, k).filter { it.similarity >= mode.minSimilarity } },
            ::aggregate, { it.hits.size >= limit })
        // Recover isolated BGE hits in small, repetitive archives.
        if (result.hits.isNotEmpty() || !mode.isFast || index.size() > 50_000L) return result
    }
    val sources = if (mode.isFast) listOf(KeySource.FAST) else listOf(KeySource.QUALITY, KeySource.LEGACY)
    val hits = searchPages(filter, sources, limit,
        { if (it.isChunk) VectorIndexStore.textChunkKey(it.id) else it.id }, TextVectorHit::similarity
    ) { keys -> index.searchTextInKeys(query, keys, keys.size).filter { it.similarity >= mode.minSimilarity } }
    return aggregate(hits)
}

internal suspend fun SearchFtsStore.searchImageRecords(
    index: VectorIndexStore, query: FloatArray, filter: SearchFilter, limit: Int
): List<Pair<IndexedImageInfo, Float>> {
    fun resolve(hits: List<VectorHit>): List<Pair<IndexedImageInfo, Float>> {
        val info = getImageInfoByIds(hits.map { it.id })
        val seen = HashSet<Long>()
        return hits.mapNotNull { hit -> info[hit.id]?.let { it to hit.similarity } }
            .filterIndexed { rank, (image, _) ->
                val first = seen.add(image.recordId)
                seen.size <= limit && (first || rank < limit)
            }
    }
    if (!filter.hasMetadataFilter) {
        return expandTopK(limit, 4096,
            { k -> index.searchImageTopK(query, k).filter { it.similarity >= MIN_VISUAL_SIMILARITY } },
            ::resolve, { hits -> hits.map { it.first.recordId }.distinct().size >= limit })
    }
    return resolve(searchPages(filter, listOf(KeySource.IMAGE), limit, VectorHit::id, VectorHit::similarity) { keys ->
        index.searchImageInKeys(query, keys, keys.size).filter { it.similarity >= MIN_VISUAL_SIMILARITY }
    })
}

private const val MIN_VISUAL_SIMILARITY = 0.18f

internal class HybridSearchEngine(
    private val ftsStore: SearchFtsStore,
    private val vectorWriter: SearchVectorWriter,
    private val fastEncoder: FastTextEncoder,
    private val textModeFlow: StateFlow<TextIndexMode>,
    private val modelManager: EmbeddingModelManager,
    private val store: BoxStore = ObjectBox.store
) {
    suspend fun search(
        query: String,
        filter: SearchFilter = SearchFilter(),
        limit: Int = DEFAULT_RESULT_LIMIT
    ): HybridSearchOutput = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        val effectiveLimit = limit.coerceAtLeast(1)
        val routeLimit = maxOf(ROUTE_TOP_K, effectiveLimit)
        if (trimmed.isEmpty() || filter.sources.isEmpty()) {
            return@withContext HybridSearchOutput(
                query = trimmed,
                highlightTerms = emptyList(),
                results = emptyList(),
                usedVectorSearch = false
            )
        }

        val terms = SearchTokenizer.extractHighlightTerms(trimmed)
        val runTextExact = SearchMatchSource.TEXT_EXACT in filter.sources
        val runOcrExact = SearchMatchSource.OCR_EXACT in filter.sources
        val runTextSemantic = SearchMatchSource.TEXT_SEMANTIC in filter.sources
        val runImageVisual = SearchMatchSource.IMAGE_VISUAL in filter.sources

        coroutineScope {
            // Route A: Exact word-frequency FTS5 search (with SQL metadata filtering)
            val textExactDeferred = async {
                if (runTextExact) ftsStore.searchTextExact(trimmed, routeLimit, filter) else emptyList()
            }
            val ocrExactDeferred = async {
                if (runOcrExact) ftsStore.searchOcrExact(trimmed, routeLimit, filter) else emptyList()
            }

            // Capture one model/namespace pair for the whole query, including metadata filtering.
            val mode = textModeFlow.value
            val gemmaReady = modelManager.downloadState.value.status == ModelDownloadStatus.READY
            val fastText = mode.isFast && runTextSemantic && UsearchNative.available
            var semanticError: String? = if (
                filter.hasSemanticSource && !gemmaReady && !fastText && !runTextExact && !runOcrExact
            ) MODEL_NOT_DOWNLOADED_ERROR else null

            val imageReady = runImageVisual && gemmaReady && ftsStore.getIndexingCounts(mode).doneImageVec > 0
            val gemma = async {
                if ((imageReady || (runTextSemantic && !mode.isFast && gemmaReady)) &&
                    vectorWriter.store(TextIndexMode.QUALITY).size() > 0L
                ) modelManager.embedQuery(trimmed) else null
            }
            val textDeferred = async {
                if (!runTextSemantic || !UsearchNative.available || (!mode.isFast && !gemmaReady)) return@async null
                val index = vectorWriter.store(mode)
                if (index.size() == 0L) return@async null
                val queryVec = if (mode.isFast) {
                    try {
                        fastEncoder.embedQuery(trimmed) ?: return@async null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        semanticError = e.message ?: e.javaClass.simpleName
                        return@async null
                    }
                } else gemma.await() ?: return@async null
                ftsStore.searchTextRecords(index, queryVec, mode, filter, routeLimit)
            }
            val imagesDeferred = async {
                if (!imageReady) return@async emptyList()
                val queryVec = gemma.await() ?: return@async emptyList()
                val index = vectorWriter.store(TextIndexMode.QUALITY)
                ftsStore.searchImageRecords(index, queryVec, filter, routeLimit)
            }

            val textExact = textExactDeferred.await()
            val ocrExact = ocrExactDeferred.await()
            val semantic = textDeferred.await()
            val visual = imagesDeferred.await()
            val usedVectors = semantic != null || gemma.await() != null
            if (!usedVectors && gemmaReady && (imageReady || (runTextSemantic && !mode.isFast))) {
                semanticError = semanticError ?: modelManager.lastError
            }
            val bestChunksByRecord = semantic?.bestChunksByRecord.orEmpty()

            val fused = RrfFusion.fuse(
                textExactRecordIds = textExact.map { it.recordId },
                ocrExactHits = ocrExact,
                textSemanticHits = semantic?.hits.orEmpty(),
                imageVisualHits = visual
            ).take(effectiveLimit)

            if (fused.isEmpty()) {
                return@coroutineScope HybridSearchOutput(
                    query = trimmed,
                    highlightTerms = terms,
                    results = emptyList(),
                    usedVectorSearch = usedVectors,
                    errorMessage = semanticError
                )
            }

            // Batch lookup from ObjectBox by ID
            val recordBox = store.boxFor(UniversalRecord::class.java)
            val recordsById = recordBox.get(fused.map { it.recordId }).associateBy { it.id }

            val items = fused.mapNotNull { candidate ->
                val record = recordsById[candidate.recordId] ?: return@mapNotNull null
                val isTextExactMatched = SearchMatchSource.TEXT_EXACT in candidate.sources
                val isTextSemanticMatched = SearchMatchSource.TEXT_SEMANTIC in candidate.sources
                val isOcrMatched = SearchMatchSource.OCR_EXACT in candidate.sources
                val isVisualMatched = SearchMatchSource.IMAGE_VISUAL in candidate.sources

                val bodyPlain = record.bodyPlainText().ifBlank { record.content }

                val textExactSnippet = if (isTextExactMatched) {
                    extractTextSnippet(bodyPlain, terms)
                } else null

                val textSemanticSnippet = if (isTextSemanticMatched) {
                    val searchableBody = buildSearchableBody(record).ifBlank { bodyPlain }
                    extractSemanticSnippet(searchableBody, terms, bestChunksByRecord[record.id])
                } else null

                val ocrItems = if (isOcrMatched) {
                    candidate.matchedOcrHits.mapNotNull { hit ->
                        val snippet = extractTextSnippet(hit.ocrText, terms)
                        if (snippet.isNotBlank() || hit.imageUrl.isNotBlank()) {
                            MatchedOcrItem(imageUrl = hit.imageUrl, snippet = snippet)
                        } else null
                    }
                } else emptyList()

                val visualItems = if (isVisualMatched) {
                    candidate.matchedVisualHits
                } else emptyList()

                SearchResultItem(
                    record = record,
                    rrfScore = candidate.score,
                    sources = candidate.sources,
                    textExactSnippet = textExactSnippet,
                    textSemanticSnippet = textSemanticSnippet,
                    textSimilarity = candidate.textSimilarity,
                    matchedOcrItems = ocrItems,
                    matchedVisualItems = visualItems
                )
            }

            HybridSearchOutput(
                query = trimmed,
                highlightTerms = terms,
                results = items,
                usedVectorSearch = usedVectors
            )
        }
    }

    private fun extractSemanticSnippet(
        text: String,
        terms: List<String>,
        matchedChunk: TextChunkInfo?
    ): String {
        if (matchedChunk != null && text.isNotEmpty()) {
            val start = matchedChunk.charStart.coerceIn(0, text.length)
            val end = matchedChunk.charEnd.coerceIn(start, text.length)
            val chunkSlice = text.substring(start, end)
            if (chunkSlice.isNotBlank()) {
                val hasTerm = terms.any { chunkSlice.contains(it, ignoreCase = true) }
                if (hasTerm) {
                    return extractTextSnippet(chunkSlice, terms)
                }
                val compact = chunkSlice.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
                val prefix = if (start > 0) "…" else ""
                val suffix = if (end < text.length || compact.length > SEMANTIC_SNIPPET_MAX_CHARS) "…" else ""
                return prefix + compact.take(SEMANTIC_SNIPPET_MAX_CHARS) + suffix
            }
        }
        return extractTextSnippet(text, terms)
    }

    private fun extractTextSnippet(text: String, terms: List<String>): String {
        val compact = text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        if (compact.length <= 120) return compact
        for (term in terms) {
            val idx = compact.indexOf(term, ignoreCase = true)
            if (idx >= 0) {
                val start = (idx - 35).coerceAtLeast(0)
                val end = (idx + term.length + 65).coerceAtMost(compact.length)
                return (if (start > 0) "…" else "") +
                    compact.substring(start, end) +
                    (if (end < compact.length) "…" else "")
            }
        }
        return compact.take(120) + "…"
    }

    internal data class AggregatedTextHits(
        val hits: List<VectorHit>,
        val bestChunksByRecord: Map<Long, TextChunkInfo>
    )

    companion object {
        const val MODEL_NOT_DOWNLOADED_ERROR = "__MODEL_NOT_DOWNLOADED__"
        private const val ROUTE_TOP_K = 40
        private const val DEFAULT_RESULT_LIMIT = 60
        private const val SEMANTIC_SNIPPET_MAX_CHARS = 140

        internal fun aggregateTextHits(
            rawHits: List<TextVectorHit>,
            chunkInfoMap: Map<Long, TextChunkInfo>,
            limit: Int
        ): AggregatedTextHits {
            if (rawHits.isEmpty() || limit <= 0) {
                return AggregatedTextHits(emptyList(), emptyMap())
            }
            val bestByRecord = LinkedHashMap<Long, Pair<Float, TextChunkInfo?>>()
            for (hit in rawHits) {
                val recordId: Long
                val chunkInfo: TextChunkInfo?
                if (hit.isChunk) {
                    val info = chunkInfoMap[hit.id] ?: continue
                    recordId = info.recordId
                    chunkInfo = info
                } else {
                    recordId = hit.id
                    chunkInfo = null
                }
                val existing = bestByRecord[recordId]
                if (existing == null || hit.similarity > existing.first) {
                    bestByRecord[recordId] = hit.similarity to chunkInfo
                }
            }
            val sorted = bestByRecord.entries
                .sortedByDescending { it.value.first }
                .take(limit)
            val hits = ArrayList<VectorHit>(sorted.size)
            val chunks = LinkedHashMap<Long, TextChunkInfo>(sorted.size)
            for ((recordId, pair) in sorted) {
                hits.add(VectorHit(id = recordId, similarity = pair.first))
                val info = pair.second
                if (info != null) {
                    chunks[recordId] = info
                }
            }
            return AggregatedTextHits(hits = hits, bestChunksByRecord = chunks)
        }
    }
}
