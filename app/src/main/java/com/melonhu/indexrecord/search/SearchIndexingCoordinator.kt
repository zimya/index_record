package com.melonhu.indexrecord.search

import android.content.Context
import android.util.Log
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.presentation.PlatformMetadataAdapters
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.recordDisplayTitle
import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticBackendMode
import io.objectbox.BoxStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal data class SearchIndexingState(
    val isPaused: Boolean = false,
    val autoIndexMode: SemanticAutoIndexMode = SemanticAutoIndexMode.OFF,
    val isCharging: Boolean = false,
    val isManualSemanticIndexing: Boolean = false,
    val imageAutoIndexMode: ImageAutoIndexMode = ImageAutoIndexMode.OFF,
    val isWifiConnected: Boolean = false,
    val isManualImageIndexing: Boolean = false,
    val isModelInitializing: Boolean = false,
    val isTextRunning: Boolean = false,
    val isDownloadRunning: Boolean = false,
    val isImageVecRunning: Boolean = false,
    val isBackfilling: Boolean = false,
    val activeBackend: String = EmbeddingModelManager.BACKEND_UNINITIALIZED,

    // 1. 文本语义
    val pendingTextCount: Int = 0,
    val doneTextCount: Int = 0,
    val failedTextCount: Int = 0,
    val totalTextCount: Int = 0,

    // 2. 图片下载 + OCR
    val pendingDownloadCount: Int = 0,
    val doneDownloadCount: Int = 0,
    val failedDownloadCount: Int = 0,
    val totalDownloadCount: Int = 0,
    val doneOcrCount: Int = 0,
    val pendingOcrCount: Int = 0,

    // 3. 图片语义（等文本语义跑完后再跑）
    val pendingImageVecCount: Int = 0,
    val doneImageVecCount: Int = 0,
    val failedImageVecCount: Int = 0,
    val totalImageVecCount: Int = 0,

    val imageCacheSizeBytes: Long = 0L,
    val modelDownloadState: ModelDownloadState = ModelDownloadState(),
    val lastError: String? = null
) {
    val isModelReady: Boolean
        get() = modelDownloadState.status == ModelDownloadStatus.READY

    val isModelDownloading: Boolean
        get() = modelDownloadState.status == ModelDownloadStatus.DOWNLOADING ||
            modelDownloadState.status == ModelDownloadStatus.VERIFYING

    val isRunning: Boolean
        get() = (!isPaused && (isTextRunning || isDownloadRunning || isImageVecRunning || isBackfilling || isModelInitializing)) ||
            isModelDownloading

    val textProgress: Float
        get() = if (totalTextCount == 0) 1f else ((doneTextCount + failedTextCount).toFloat() / totalTextCount).coerceIn(0f, 1f)

    // A queued download also has pending OCR. Count each image just once, through OCR.
    val pendingImageCount: Int get() = maxOf(pendingDownloadCount, pendingOcrCount)
    val finishedImageCount: Int get() = totalDownloadCount - pendingImageCount
    val failedImageCount: Int get() = maxOf(failedDownloadCount, finishedImageCount - doneOcrCount)

    val downloadProgress: Float
        get() = if (totalDownloadCount == 0) 1f else (finishedImageCount.toFloat() / totalDownloadCount).coerceIn(0f, 1f)

    val imageVecProgress: Float
        get() = if (totalImageVecCount == 0) 1f else ((doneImageVecCount + failedImageVecCount).toFloat() / totalImageVecCount).coerceIn(0f, 1f)

    val pendingTotalCount: Int
        get() = if (isModelReady) {
            pendingTextCount + pendingImageCount + pendingImageVecCount
        } else {
            pendingImageCount
        }

    val overallProgressPercent: Float
        get() {
            if (!isModelReady) {
                if (isModelDownloading) {
                    return (modelDownloadState.progress * 100f).coerceIn(0f, 100f)
                }
                return if (totalDownloadCount == 0) 100f else (downloadProgress * 100f).coerceIn(0f, 100f)
            }
            val total = totalTextCount + totalDownloadCount + totalImageVecCount
            if (total == 0) return 100f
            val completed = (doneTextCount + failedTextCount) +
                finishedImageCount +
                (doneImageVecCount + failedImageVecCount)
            return (completed.toFloat() * 100f / total.toFloat()).coerceIn(0f, 100f)
        }

    val isWaitingForTextBeforeImageVec: Boolean
        get() = isModelReady && pendingTextCount > 0 && pendingImageVecCount > 0 && !isImageVecRunning

    val isSemanticAutoAllowed: Boolean
        get() = autoIndexMode.allowsAutoIndexing(isCharging)

    val canRunSemanticNow: Boolean
        get() = !isPaused && (isSemanticAutoAllowed || isManualSemanticIndexing)

    val hasPendingSemanticWork: Boolean
        get() = isModelReady && (pendingTextCount > 0 || pendingImageVecCount > 0)

    val isSemanticWaitingForPolicy: Boolean
        get() = hasPendingSemanticWork && !isPaused && !isSemanticAutoAllowed && !isManualSemanticIndexing

    val isImageAutoAllowed: Boolean
        get() = imageAutoIndexMode.allowsAutoIndexing(isWifiConnected)

    val canRunImageNow: Boolean
        get() = !isPaused && (isImageAutoAllowed || isManualImageIndexing)

    val hasPendingImageWork: Boolean
        get() = pendingDownloadCount > 0 || pendingOcrCount > 0

    val isImageWaitingForPolicy: Boolean
        get() = hasPendingImageWork && !isPaused && !isImageAutoAllowed && !isManualImageIndexing

    val isAnyWaitingForPolicy: Boolean
        get() = isSemanticWaitingForPolicy || isImageWaitingForPolicy
}

internal class SearchIndexingCoordinator(
    context: Context,
    private val store: BoxStore = ObjectBox.store,
    internal val ftsStore: SearchFtsStore,
    internal val vectorStore: VectorIndexStore,
    internal val modelManager: EmbeddingModelManager,
    internal val imageProcessor: ImageSearchProcessor,
    private val autoIndexModeFlow: StateFlow<SemanticAutoIndexMode> = RecordSettings.semanticAutoIndexMode,
    private val isChargingFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val imageAutoIndexModeFlow: StateFlow<ImageAutoIndexMode> = RecordSettings.imageAutoIndexMode,
    private val isWifiConnectedFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val backendModeFlow: StateFlow<SemanticBackendMode> = RecordSettings.semanticBackendMode,
    private val imageCacheLimitBytesFlow: StateFlow<Long> = RecordSettings.imageCacheLimitBytes
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val backfillChannel = Channel<Unit>(Channel.CONFLATED)
    private val gpuWakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val downloadWakeChannel = Channel<Unit>(Channel.CONFLATED)

    private val _isPaused = MutableStateFlow(false)
    private val _manualSemanticIndexing = MutableStateFlow(false)
    private val _manualImageIndexing = MutableStateFlow(false)
    private val _state = MutableStateFlow(SearchIndexingState())
    val state: StateFlow<SearchIndexingState> = _state.asStateFlow()

    private val isBackfillingFlag = AtomicBoolean(false)
    private val isTextRunningFlag = AtomicBoolean(false)
    private val isImageVecRunningFlag = AtomicBoolean(false)
    private val isDownloadRunningFlag = AtomicBoolean(false)

    private val vectorWriter = SearchVectorWriter(ftsStore, vectorStore)
    private val progressUpdates = Channel<Unit>(Channel.CONFLATED)
    private val ocrSemaphore = Semaphore(OCR_CONCURRENCY)

    init {
        refreshCounts()
        scope.launch {
            for (signal in progressUpdates) {
                refreshCounts()
                delay(350)
            }
        }
        scope.launch {
            modelManager.activeBackendFlow.collect { backend ->
                _state.update { it.copy(activeBackend = backend) }
            }
        }
        scope.launch {
            modelManager.downloadState.collect { dlState ->
                _state.update {
                    it.copy(
                        modelDownloadState = dlState,
                        activeBackend = modelManager.activeBackend
                    )
                }
                if (dlState.status == ModelDownloadStatus.READY && canRunSemanticIndexing()) {
                    gpuWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            autoIndexModeFlow.drop(1).collect {
                _manualSemanticIndexing.value = false
                refreshCounts()
                if (canRunSemanticIndexing()) {
                    gpuWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            isChargingFlow.drop(1).collect { charging ->
                if (!charging && autoIndexModeFlow.value == SemanticAutoIndexMode.CHARGING_ONLY) {
                    _manualSemanticIndexing.value = false
                }
                refreshCounts()
                if (canRunSemanticIndexing()) {
                    gpuWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            imageAutoIndexModeFlow.drop(1).collect {
                _manualImageIndexing.value = false
                refreshCounts()
                if (canRunImageDownloadAndOcr()) {
                    downloadWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            isWifiConnectedFlow.drop(1).collect { wifi ->
                if (!wifi && imageAutoIndexModeFlow.value == ImageAutoIndexMode.WIFI_ONLY) {
                    _manualImageIndexing.value = false
                }
                refreshCounts()
                if (canRunImageDownloadAndOcr()) {
                    downloadWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            backendModeFlow.drop(1).collect {
                modelManager.resetIfBackendMismatch()
                refreshCounts()
            }
        }
        scope.launch {
            imageCacheLimitBytesFlow.drop(1).collect {
                imageProcessor.trimCacheIfNeeded()
                refreshCounts()
            }
        }
        scope.launch {
            for (signal in backfillChannel) {
                runBackfill()
            }
        }
        scope.launch {
            for (signal in gpuWakeChannel) {
                runGpuLoop()
            }
        }
        scope.launch {
            for (signal in downloadWakeChannel) {
                runDownloadAndOcrLoop()
            }
        }
    }

    private fun canRunSemanticIndexing(): Boolean {
        if (_isPaused.value || modelManager.downloadState.value.status != ModelDownloadStatus.READY) return false
        return autoIndexModeFlow.value.allowsAutoIndexing(isChargingFlow.value) ||
            _manualSemanticIndexing.value
    }

    private fun canRunImageDownloadAndOcr(): Boolean {
        if (_isPaused.value) return false
        return imageAutoIndexModeFlow.value.allowsAutoIndexing(isWifiConnectedFlow.value) ||
            _manualImageIndexing.value
    }

    private fun wakeWorkersIfAllowed() {
        if (_isPaused.value) return
        if (canRunSemanticIndexing()) {
            gpuWakeChannel.trySend(Unit)
        }
        if (canRunImageDownloadAndOcr()) {
            downloadWakeChannel.trySend(Unit)
        }
    }

    fun start() {
        scope.launch {
            imageProcessor.trimCacheIfNeeded()
            refreshCounts()
        }
        backfillChannel.trySend(Unit)
        wakeWorkersIfAllowed()
    }

    /** Called when user enters Search tab: ensures allowed pipelines are awake immediately. */
    fun boostForSearchScreen() {
        wakeWorkersIfAllowed()
    }

    fun pause() {
        _isPaused.value = true
        _manualSemanticIndexing.value = false
        _manualImageIndexing.value = false
        refreshCounts()
    }

    fun resume() {
        _isPaused.value = false
        val counts = ftsStore.getIndexingCounts()
        if (!autoIndexModeFlow.value.allowsAutoIndexing(isChargingFlow.value) &&
            modelManager.isModelDownloaded() &&
            (counts.pendingText > 0 || counts.pendingImageVec > 0)
        ) {
            _manualSemanticIndexing.value = true
        }
        if (!imageAutoIndexModeFlow.value.allowsAutoIndexing(isWifiConnectedFlow.value) &&
            (counts.pendingDownload > 0 || counts.pendingOcr > 0)
        ) {
            _manualImageIndexing.value = true
        }
        refreshCounts()
        wakeWorkersIfAllowed()
        backfillChannel.trySend(Unit)
    }

    fun retryFailed() {
        scope.launch {
            ftsStore.resetFailedToPending()
            refreshCounts()
            wakeWorkersIfAllowed()
        }
    }

    fun clearImageCache() {
        scope.launch {
            imageProcessor.clearCache()
            refreshCounts()
        }
    }

    fun startModelDownload() {
        modelManager.startDownload {
            if (canRunSemanticIndexing()) {
                gpuWakeChannel.trySend(Unit)
            }
        }
    }

    fun pauseModelDownload() {
        modelManager.pauseDownload()
    }

    fun cancelModelDownload() {
        modelManager.cancelDownload()
    }

    fun deleteDownloadedModel() {
        scope.launch {
            _manualSemanticIndexing.value = false
            modelManager.deleteDownloadedModel()
            refreshCounts()
        }
    }

    fun clearAllIndexes() {
        _isPaused.value = true
        _manualSemanticIndexing.value = false
        _manualImageIndexing.value = false
        scope.launch {
            vectorWriter.clear()
            imageProcessor.clearCache()
            _isPaused.value = false
            refreshCounts()
        }
    }

    /**
     * Lightweight incremental write on the caller's ingestion path:
     * writes FTS5 inverted index immediately and wakes async vector/download+OCR workers.
     */
    fun onRecordsPersisted(records: List<UniversalRecord>) {
        if (records.isEmpty()) return
        val inputs = records.mapNotNull { record ->
            if (record.id <= 0L) return@mapNotNull null
            toTextInput(record)
        }
        if (inputs.isEmpty()) return
        vectorWriter.upsertRecords(inputs)
        progressUpdates.trySend(Unit)
        wakeWorkersIfAllowed()
    }

    private suspend fun awaitIfPaused() {
        if (!_isPaused.value) return
        vectorWriter.flush()
        refreshCounts()
        _isPaused.filter { !it }.first()
    }

    private suspend fun runBackfill() {
        isBackfillingFlag.set(true)
        refreshCounts()
        try {
            val recordBox = store.boxFor(UniversalRecord::class.java)

            // Fast metadata backfill for rows created before metadata columns existed.
            while (true) {
                awaitIfPaused()
                val needMetaIds = ftsStore.recordIdsNeedingMetadata(METADATA_BACKFILL_BATCH)
                if (needMetaIds.isEmpty()) break
                val records = recordBox.get(needMetaIds)
                val byId = records.associateBy { it.id }
                val updates = needMetaIds.map { id ->
                    val r = byId[id]
                    if (r != null) {
                        RecordMetadataUpdate(
                            recordId = id,
                            captureTime = r.captureTime,
                            platform = r.platform.ifBlank { "unknown" },
                            recordType = r.recordType,
                            sourceApp = RecordContentPolicy.sourceApp(r)
                        )
                    } else {
                        RecordMetadataUpdate(
                            recordId = id,
                            captureTime = 0L,
                            platform = "deleted",
                            recordType = "",
                            sourceApp = ""
                        )
                    }
                }
                ftsStore.updateRecordMetadataBatch(updates)
            }

            // On resume most records already have FTS rows. Compare ids before
            // materializing full bodies and metadata from ObjectBox.
            val existingIds = ftsStore.getAllIndexedRecordIds()
            val ids = recordBox.query().orderDesc(UniversalRecord_.id).build().use { it.findIds() }
            val missing = ids.asSequence().filterNot { it in existingIds }
            for (batch in missing.chunked(BACKFILL_CHUNK_SIZE)) {
                awaitIfPaused()
                vectorWriter.upsertRecords(recordBox.get(batch).map(::toTextInput))
                progressUpdates.trySend(Unit)
                wakeWorkersIfAllowed()
            }

            if (!ftsStore.isSpecialBackfillDone()) {
                val specialIds = recordBox.query(
                    UniversalRecord_.recordType.equal("question")
                        .or(UniversalRecord_.recordType.equal("subject"))
                ).build().use { it.findIds() }
                for (batch in specialIds.asSequence().filter { it in existingIds }.chunked(BACKFILL_CHUNK_SIZE)) {
                    awaitIfPaused()
                    vectorWriter.upsertRecords(recordBox.get(batch).map(::toTextInput))
                    wakeWorkersIfAllowed()
                }
                ftsStore.markSpecialBackfillDone()
            }

            if (!ftsStore.isTextChunkMigrationDone()) {
                migrateLegacyLongTextRecords(recordBox)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Backfill failed", t)
        } finally {
            isBackfillingFlag.set(false)
            flushVectorsIfIdle()
            refreshCounts()
        }
    }

    private suspend fun migrateLegacyLongTextRecords(recordBox: io.objectbox.Box<UniversalRecord>) {
        var afterRecordId = 0L
        while (true) {
            awaitIfPaused()
            val batchIds = ftsStore.nextLegacyDoneTextRecordIds(afterRecordId, BACKFILL_CHUNK_SIZE)
            if (batchIds.isEmpty()) break
            afterRecordId = batchIds.last()

            val recordsById = recordBox.get(batchIds).associateBy { it.id }
            val toReindex = ArrayList<Long>()
            for (recordId in batchIds) {
                val record = recordsById[recordId] ?: continue
                if (buildSearchableBody(record).length > TextChunker.CHUNK_SIZE) {
                    toReindex.add(recordId)
                }
            }
            if (toReindex.isNotEmpty()) {
                ftsStore.resetRecordsToPendingForChunking(toReindex)
                refreshCounts()
                wakeWorkersIfAllowed()
            }
        }
        ftsStore.markTextChunkMigrationDone()
    }

    /**
     * Dedicated GPU inference worker:
     * 1. Runs text semantic embeddings first without waiting for any image download or OCR.
     * 2. Once all pending text records are embedded, runs image visual embeddings from cached files.
     */
    private suspend fun runGpuLoop() {
        try {
            if (!canRunSemanticIndexing()) {
                return
            }
            if (!modelManager.isModelDownloaded()) {
                _manualSemanticIndexing.value = false
                return
            }
            if (ftsStore.nextPendingTextRecordIds(1).isEmpty() && ftsStore.nextPendingVectorImages(1).isEmpty()) {
                if (_manualSemanticIndexing.value && ftsStore.getIndexingCounts().pendingImageVec == 0) {
                    _manualSemanticIndexing.value = false
                }
                return
            }

            _state.update { it.copy(isModelInitializing = true) }
            val modelReady = modelManager.ensureInitialized()
            _state.update {
                it.copy(
                    isModelInitializing = false,
                    activeBackend = modelManager.activeBackend,
                    lastError = if (!modelReady) modelManager.lastInitError else null
                )
            }
            if (!modelReady || !canRunSemanticIndexing()) return

            val recordBox = store.boxFor(UniversalRecord::class.java)
            while (canRunSemanticIndexing()) {
                if (ftsStore.nextPendingTextRecordIds(1).isNotEmpty()) {
                    isTextRunningFlag.set(true)
                    isImageVecRunningFlag.set(false)
                    refreshCounts()
                    runTextPipeline(
                        batchSize = TEXT_INFERENCE_BATCH,
                        allowed = ::canRunSemanticIndexing,
                        nextPage = { before -> ftsStore.nextTextPage(before, TEXT_PAGE_SIZE) },
                        prepare = { page ->
                            val records = recordBox.get(page.keys.toList()).associateBy { it.id }
                            val docs = page.map { (id, hash) ->
                                val record = records[id] ?: return@map TextIndexDocument(id, hash, "", "")
                                val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
                                TextIndexDocument(
                                    id, hash, recordDisplayTitle(record, metadata), buildSearchableBody(record, metadata)
                                )
                            }
                            ftsStore.prepareTextPage(docs)
                        },
                        infer = modelManager::embedDocuments,
                        persist = { results ->
                            vectorWriter.writeText(results)
                            progressUpdates.trySend(Unit)
                        }
                    )
                    // Recheck the head for records captured while paging through the backlog.
                    continue
                }

                isTextRunningFlag.set(false)
                val readyImages = ftsStore.nextPendingVectorImages(IMAGE_VEC_BATCH_SIZE)
                if (readyImages.isEmpty()) break
                isImageVecRunningFlag.set(true)
                progressUpdates.trySend(Unit)
                for (task in readyImages) {
                    if (!canRunSemanticIndexing() || ftsStore.nextPendingTextRecordIds(1).isNotEmpty()) break
                    imageProcessor.withImage(task.imageUrl, ::canRunSemanticIndexing) { file ->
                        if (!canRunSemanticIndexing()) return@withImage
                        val bytes = file?.let { imageProcessor.encodeVisionBytes(it) }
                        val vector = bytes?.let { modelManager.embedImage(it) }
                        vectorWriter.writeImage(task.imageId, vector)
                        progressUpdates.trySend(Unit)
                    }
                }
            }

            if (canRunSemanticIndexing()) {
                val remaining = ftsStore.getIndexingCounts()
                if (remaining.pendingText == 0 && remaining.pendingImageVec == 0) {
                    _manualSemanticIndexing.value = false
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "GPU indexing worker error", t)
            _state.update {
                it.copy(
                    isModelInitializing = false,
                    lastError = t.message ?: t.javaClass.simpleName
                )
            }
        } finally {
            isTextRunningFlag.set(false)
            isImageVecRunningFlag.set(false)
            flushVectorsIfIdle()
            refreshCounts()
        }
    }

    // Downloads may wake the GPU one image at a time. Let the last active worker
    // publish the final snapshot instead of saving after every network response.
    private fun flushVectorsIfIdle() {
        if (isTextRunningFlag.get() || isImageVecRunningFlag.get() ||
            isDownloadRunningFlag.get() || isBackfillingFlag.get()
        ) return
        runCatching { vectorWriter.flush() }.onFailure { error ->
            Log.e(TAG, "Vector snapshot failed", error)
            _state.update { it.copy(lastError = error.message ?: error.javaClass.simpleName) }
        }
    }

    private suspend fun runDownloadAndOcrLoop() {
        if (!canRunImageDownloadAndOcr()) return
        isDownloadRunningFlag.set(true)
        refreshCounts()
        try {
            runImagePipeline(
                window = IMAGE_WINDOW,
                allowed = ::canRunImageDownloadAndOcr,
                pending = ftsStore::nextPendingDownloadOrOcrImages
            ) { tasks ->
                imageProcessor.withImage(tasks.first().imageUrl, ::canRunImageDownloadAndOcr) { file ->
                    if (file == null && !canRunImageDownloadAndOcr()) return@withImage
                    for (task in tasks) {
                        if (file == null || task.downloadStatus != IndexStatus.DONE) {
                            ftsStore.markImageDownloaded(
                                task.imageId, if (file == null) IndexStatus.FAILED else IndexStatus.DONE
                            )
                        }
                    }
                    progressUpdates.trySend(Unit)
                    if (file == null) return@withImage
                    if (canRunSemanticIndexing() && !isTextRunningFlag.get()) gpuWakeChannel.trySend(Unit)
                    val ocrTasks = tasks.filter { it.ocrStatus == IndexStatus.PENDING }
                    if (ocrTasks.isEmpty() || !canRunImageDownloadAndOcr()) return@withImage
                    ocrSemaphore.withPermit {
                        if (!canRunImageDownloadAndOcr()) return@withPermit
                        val text = imageProcessor.extractOcrText(file)
                        for (task in ocrTasks) {
                            ftsStore.markImageOcrResult(
                                task.imageId, task.recordId, text,
                                if (text == null) IndexStatus.FAILED else IndexStatus.DONE
                            )
                        }
                        progressUpdates.trySend(Unit)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Image download/OCR pool error", t)
            _state.update {
                it.copy(lastError = t.message ?: t.javaClass.simpleName)
            }
        } finally {
            isDownloadRunningFlag.set(false)
            flushVectorsIfIdle()
            val counts = ftsStore.getIndexingCounts()
            if (_manualImageIndexing.value && counts.pendingDownload == 0 && counts.pendingOcr == 0) {
                _manualImageIndexing.value = false
            }
            if (_manualSemanticIndexing.value && counts.pendingText == 0 && counts.pendingImageVec == 0) {
                _manualSemanticIndexing.value = false
            }
            refreshCounts()
        }
    }

    @Synchronized
    private fun refreshCounts() {
        val counts = ftsStore.getIndexingCounts()
        val semanticAllowed = canRunSemanticIndexing()
        val imageAllowed = canRunImageDownloadAndOcr()
        _state.update {
            it.copy(
                isPaused = _isPaused.value,
                autoIndexMode = autoIndexModeFlow.value,
                isCharging = isChargingFlow.value,
                isManualSemanticIndexing = _manualSemanticIndexing.value,
                imageAutoIndexMode = imageAutoIndexModeFlow.value,
                isWifiConnected = isWifiConnectedFlow.value,
                isManualImageIndexing = _manualImageIndexing.value,
                isTextRunning = semanticAllowed && isTextRunningFlag.get(),
                isDownloadRunning = imageAllowed && isDownloadRunningFlag.get(),
                isImageVecRunning = semanticAllowed && isImageVecRunningFlag.get(),
                isBackfilling = !_isPaused.value && isBackfillingFlag.get(),
                activeBackend = modelManager.activeBackend,
                pendingTextCount = counts.pendingText,
                doneTextCount = counts.doneText,
                failedTextCount = counts.failedText,
                totalTextCount = counts.totalText,
                pendingDownloadCount = counts.pendingDownload,
                doneDownloadCount = counts.doneDownload,
                failedDownloadCount = counts.failedDownload,
                totalDownloadCount = counts.totalImages,
                doneOcrCount = counts.doneOcr,
                pendingOcrCount = counts.pendingOcr,
                pendingImageVecCount = counts.pendingImageVec,
                doneImageVecCount = counts.doneImageVec,
                failedImageVecCount = counts.failedImageVec,
                totalImageVecCount = counts.totalImages,
                imageCacheSizeBytes = imageProcessor.getCacheSizeBytes(),
                modelDownloadState = modelManager.downloadState.value
            )
        }
    }

    private fun toTextInput(record: UniversalRecord): RecordTextInput {
        val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
        return RecordTextInput(
            recordId = record.id,
            title = recordDisplayTitle(record, metadata),
            author = record.authorName,
            bodyText = buildSearchableBody(record, metadata),
            imageUrls = ImageSearchProcessor.extractImageUrls(record),
            captureTime = record.captureTime,
            platform = record.platform.ifBlank { "unknown" },
            recordType = record.recordType,
            sourceApp = RecordContentPolicy.sourceApp(record)
        )
    }

    companion object {
        private const val TAG = "SearchIndexing"
        private const val BACKFILL_CHUNK_SIZE = 200
        private const val METADATA_BACKFILL_BATCH = 500
        private const val TEXT_PAGE_SIZE = 32
        private const val TEXT_INFERENCE_BATCH = 4
        private const val IMAGE_VEC_BATCH_SIZE = 12
        private const val IMAGE_WINDOW = 24
        private const val OCR_CONCURRENCY = 2

        fun create(
            context: Context,
            store: BoxStore = ObjectBox.store,
            autoIndexModeFlow: StateFlow<SemanticAutoIndexMode> = RecordSettings.semanticAutoIndexMode,
            isChargingFlow: StateFlow<Boolean> = MutableStateFlow(false),
            imageAutoIndexModeFlow: StateFlow<ImageAutoIndexMode> = RecordSettings.imageAutoIndexMode,
            isWifiConnectedFlow: StateFlow<Boolean> = MutableStateFlow(false),
            backendModeFlow: StateFlow<SemanticBackendMode> = RecordSettings.semanticBackendMode,
            imageCacheLimitBytesFlow: StateFlow<Long> = RecordSettings.imageCacheLimitBytes
        ): SearchIndexingCoordinator {
            val appCtx = context.applicationContext
            val ftsDbFile = File(appCtx.filesDir, "search_index.db")
            val vectorFile = File(appCtx.filesDir, VectorIndexStore.VECTOR_INDEX_FILENAME)
            return SearchIndexingCoordinator(
                context = appCtx,
                store = store,
                ftsStore = SearchFtsStore(ftsDbFile.absolutePath),
                vectorStore = VectorIndexStore(vectorFile),
                modelManager = EmbeddingModelManager(appCtx, backendModeFlow),
                imageProcessor = ImageSearchProcessor(appCtx) { imageCacheLimitBytesFlow.value },
                autoIndexModeFlow = autoIndexModeFlow,
                isChargingFlow = isChargingFlow,
                imageAutoIndexModeFlow = imageAutoIndexModeFlow,
                isWifiConnectedFlow = isWifiConnectedFlow,
                backendModeFlow = backendModeFlow,
                imageCacheLimitBytesFlow = imageCacheLimitBytesFlow
            )
        }
    }
}
