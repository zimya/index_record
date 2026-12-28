package com.melonhu.indexrecord.search

import android.content.Context
import android.util.Log
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.recordStoreGeneration
import com.melonhu.indexrecord.presentation.PlatformMetadataAdapters
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.recordDisplayTitle
import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticBackendMode
import io.objectbox.BoxStore
import kotlinx.coroutines.CancellationException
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
import java.util.concurrent.atomic.AtomicReference

// ObjectBox maps absent primitive columns to zero when reading an entity, but
// its index distinguishes an absent value from an explicitly written zero.
internal fun legacyIndexRows(before: Long) = UniversalRecord_.id.less(before).and(
    UniversalRecord_.changeId.isNull().or(UniversalRecord_.changeId.equal(0L))
)

// Keep the two high-volume queues moving when Gemma also needs the CPU.
// A GPU backend can process visual embeddings concurrently.
internal fun deferCpuVision(
    mode: TextIndexMode,
    backendMode: SemanticBackendMode,
    activeBackend: String,
    textRunning: Boolean,
    downloadRunning: Boolean
) = mode.isFast && (textRunning || downloadRunning) &&
    (backendMode == SemanticBackendMode.CPU_ONLY || activeBackend == EmbeddingModelManager.BACKEND_CPU)

// A visual worker may need to download an evicted file even after OCR has finished.
internal fun IndexingCounts.needsImageAccess(visionEnabled: Boolean): Boolean =
    pendingDownload > 0 || pendingOcr > 0 || (visionEnabled && pendingImageVec > 0)

internal data class SearchIndexingState(
    val textMode: TextIndexMode = TextIndexMode.QUALITY,
    val contentVersion: Long = 0,
    val vectorAvailable: Boolean = true,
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
    val isCpuVisionDeferred: Boolean = false,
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
    val pendingImageCount: Int = maxOf(pendingDownloadCount, pendingOcrCount),
    val failedImageCount: Int = maxOf(failedDownloadCount, totalDownloadCount - pendingImageCount - doneOcrCount),

    // 3. 图片语义（与 BGE 文本并行，与 Gemma 文本共用引擎）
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

    val isTextModelReady: Boolean get() = vectorAvailable && (textMode.isFast || isModelReady)

    val isModelDownloading: Boolean
        get() = modelDownloadState.status == ModelDownloadStatus.DOWNLOADING ||
            modelDownloadState.status == ModelDownloadStatus.VERIFYING

    val isRunning: Boolean
        get() = (!isPaused && (isTextRunning || isDownloadRunning || isImageVecRunning || isBackfilling || isModelInitializing)) ||
            isModelDownloading

    val textProgress: Float
        get() = if (totalTextCount == 0) 1f else ((doneTextCount + failedTextCount).toFloat() / totalTextCount).coerceIn(0f, 1f)

    val finishedImageCount: Int get() = totalDownloadCount - pendingImageCount

    val downloadProgress: Float
        get() = if (totalDownloadCount == 0) 1f else (finishedImageCount.toFloat() / totalDownloadCount).coerceIn(0f, 1f)

    val imageVecProgress: Float
        get() = if (totalImageVecCount == 0) 1f else ((doneImageVecCount + failedImageVecCount).toFloat() / totalImageVecCount).coerceIn(0f, 1f)

    val pendingTotalCount: Int
        get() = pendingImageCount + (if (isTextModelReady) pendingTextCount else 0) +
            (if (isModelReady) pendingImageVecCount else 0)

    val overallProgressPercent: Float
        get() {
            if (!isTextModelReady && isModelDownloading) return modelDownloadState.progress * 100f
            val total = totalDownloadCount + (if (isTextModelReady) totalTextCount else 0) +
                (if (isModelReady) totalImageVecCount else 0)
            if (total == 0) return 100f
            return ((total - pendingTotalCount) * 100f / total).coerceIn(0f, 100f)
        }

    val isWaitingForTextBeforeImageVec: Boolean
        get() = !textMode.isFast && isModelReady && pendingTextCount > 0 && pendingImageVecCount > 0 && !isImageVecRunning

    val isSemanticAutoAllowed: Boolean
        get() = autoIndexMode.allowsAutoIndexing(isCharging)

    val canRunSemanticNow: Boolean
        get() = !isPaused && (isSemanticAutoAllowed || isManualSemanticIndexing)

    val hasPendingSemanticWork: Boolean
        get() = (isTextModelReady && pendingTextCount > 0) || (isModelReady && pendingImageVecCount > 0)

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
    internal val textModeFlow: StateFlow<TextIndexMode> = RecordSettings.textIndexMode,
    private val imageCacheLimitBytesFlow: StateFlow<Long> = RecordSettings.imageCacheLimitBytes
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val backfillChannel = Channel<Unit>(Channel.CONFLATED)
    private val gpuWakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val fastWakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val gemmaReady get() = modelManager.downloadState.value.status == ModelDownloadStatus.READY
    private val textMode get() = textModeFlow.value
    private val downloadWakeChannel = Channel<Unit>(Channel.CONFLATED)

    private val _isPaused = MutableStateFlow(false)
    // Bound a one-off download grant to captures that already exist, even when
    // SQLite has not seen their URLs yet. Zero includes records predating changeId.
    private class ManualRun(val through: Long) {
        @Volatile var visionFailed = false
    }
    private val imageGrant = AtomicReference<ManualRun?>()
    private val semanticGrant = AtomicReference<ManualRun?>()
    private val controls = Any()
    private var commandVersion = 0L
    private val publicationLock = Any()
    private val _state = MutableStateFlow(SearchIndexingState())
    val state: StateFlow<SearchIndexingState> = _state.asStateFlow()

    private val isBackfillingFlag = AtomicBoolean(false)
    private val isTextRunningFlag = AtomicBoolean(false)
    private val isFastRunningFlag = AtomicBoolean(false)
    private val isImageVecRunningFlag = AtomicBoolean(false)
    private val isDownloadRunningFlag = AtomicBoolean(false)

    internal val fastEncoder = FastTextEncoder(context.assets) { textMode.isFast }
    internal val vectorWriter = SearchVectorWriter(
        ftsStore, vectorStore, File(context.filesDir, VectorIndexStore.FAST_INDEX_FILENAME)
    )
    private val contentVersion = java.util.concurrent.atomic.AtomicLong()
    private val progressUpdates = Channel<Unit>(Channel.CONFLATED)
    private val ocrSemaphore = Semaphore(OCR_CONCURRENCY)
    private var ocrWriteError: String? = null

    // The progress worker and the last downloader may drain the same durable
    // queue. Publish a new content version before reporting an idle pipeline.
    @Synchronized
    private fun publishOcrProgress(): Boolean {
        try {
            if (ftsStore.flushOcr() > 0) contentVersion.incrementAndGet()
            refreshCounts()
            ocrWriteError?.let { error ->
                _state.update { if (it.lastError == error) it.copy(lastError = null) else it }
                ocrWriteError = null
            }
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            Log.e(TAG, "Cannot refresh search progress", e)
            ocrWriteError = "OCR · ${e.message ?: e.javaClass.simpleName}"
            _state.update { it.copy(lastError = ocrWriteError) }
            return false
        }
    }

    init {
        reconcileGeneration()
        refreshCounts()
        scope.launch {
            var retryMs = 1000L
            for (signal in progressUpdates) {
                if (publishOcrProgress()) {
                    retryMs = 1000L
                    delay(350)
                } else {
                    delay(retryMs)
                    retryMs = minOf(30_000L, 2 * retryMs)
                    progressUpdates.trySend(Unit)
                }
            }
        }
        progressUpdates.trySend(Unit)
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
                if (dlState.status != ModelDownloadStatus.READY) {
                    releaseImagePermissionIfIdle(visionEnabled = false)
                    refreshCounts()
                }
                if (dlState.status == ModelDownloadStatus.READY && canRunSemanticIndexing()) {
                    wakeSemanticWorkers()
                }
            }
        }
        scope.launch {
            autoIndexModeFlow.drop(1).collect {
                semanticGrant.set(null)
                releaseImagePermissionIfIdle()
                refreshCounts()
                if (canRunSemanticIndexing()) {
                    wakeSemanticWorkers()
                }
            }
        }
        scope.launch {
            isChargingFlow.drop(1).collect { charging ->
                if (!charging && autoIndexModeFlow.value == SemanticAutoIndexMode.CHARGING_ONLY) {
                    semanticGrant.set(null)
                    releaseImagePermissionIfIdle()
                }
                refreshCounts()
                if (canRunSemanticIndexing()) {
                    wakeSemanticWorkers()
                }
            }
        }
        scope.launch {
            imageAutoIndexModeFlow.drop(1).collect {
                imageGrant.set(null)
                refreshCounts()
                if (canRunImageDownloadAndOcr()) {
                    downloadWakeChannel.trySend(Unit)
                }
            }
        }
        scope.launch {
            isWifiConnectedFlow.drop(1).collect { wifi ->
                if (!wifi && imageAutoIndexModeFlow.value == ImageAutoIndexMode.WIFI_ONLY) {
                    imageGrant.set(null)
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
                if (canRunSemanticIndexing()) wakeSemanticWorkers()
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
            textModeFlow.collect { mode ->
                _state.update { it.copy(lastError = null) }
                if (!mode.isFast && !gemmaReady) semanticGrant.set(null)
                releaseImagePermissionIfIdle()
                refreshCounts()
                if (!mode.isFast) fastEncoder.release()
                if (canRunSemanticIndexing()) wakeSemanticWorkers()
            }
        }
        scope.launch {
            for (signal in fastWakeChannel) runFastLoop()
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

    private fun wakeSemanticWorkers() {
        if (textMode.isFast) fastWakeChannel.trySend(Unit)
        if (gemmaReady) gpuWakeChannel.trySend(Unit)
    }

    private fun canRunSemanticIndexing(): Boolean {
        if (!UsearchNative.available || _isPaused.value || (!textMode.isFast && !gemmaReady)) return false
        return autoIndexModeFlow.value.allowsAutoIndexing(isChargingFlow.value) ||
            semanticGrant.get() != null
    }

    private fun allowedImageChange(): Long = when {
        _isPaused.value -> -1L
        imageAutoIndexModeFlow.value.allowsAutoIndexing(isWifiConnectedFlow.value) -> Long.MAX_VALUE
        else -> imageGrant.get()?.through ?: -1L
    }

    private fun canRunImageDownloadAndOcr() = allowedImageChange() >= 0L

    private fun wakeWorkersIfAllowed() {
        if (_isPaused.value) return
        if (canRunSemanticIndexing()) {
            wakeSemanticWorkers()
        }
        if (canRunImageDownloadAndOcr()) {
            downloadWakeChannel.trySend(Unit)
        }
    }

    fun scheduleBackfill() {
        backfillChannel.trySend(Unit)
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

    // UI commands never wait for SQLite, the publication lock or a native snapshot.
    fun pause() {
        synchronized(controls) {
            commandVersion++
            _isPaused.value = true
            semanticGrant.set(null)
            imageGrant.set(null)
            _state.update {
                it.copy(isPaused = true, isManualSemanticIndexing = false, isManualImageIndexing = false,
                    isTextRunning = false, isImageVecRunning = false, isDownloadRunning = false, isBackfilling = false)
            }
        }
    }

    fun resume() {
        val request = synchronized(controls) { ++commandVersion }
        scope.launch {
            val through: Long
            val counts: IndexingCounts
            val backfill: Boolean
            try {
                through = store.boxFor(UniversalRecord::class.java).query()
                    .orderDesc(UniversalRecord_.changeId).build().use { it.findFirst()?.changeId ?: 0L }
                backfill = needsBackfill(through)
                counts = ftsStore.getIndexingCounts(textMode)
            } catch (e: Exception) {
                synchronized(controls) {
                    if (request == commandVersion) _state.update { it.copy(lastError = e.message ?: e.javaClass.simpleName) }
                }
                return@launch
            }
            synchronized(controls) {
                if (request != commandVersion) return@launch
                _state.update { it.copy(lastError = null) }
                val run = ManualRun(through)
                val manualSemantic =
                    !autoIndexModeFlow.value.allowsAutoIndexing(isChargingFlow.value) &&
                    ((textMode.isFast && counts.pendingText > 0) ||
                        (gemmaReady && (counts.pendingText > 0 || counts.pendingImageVec > 0)) ||
                        (backfill && (textMode.isFast || gemmaReady)))
                val manualImages = !imageAutoIndexModeFlow.value.allowsAutoIndexing(isWifiConnectedFlow.value) &&
                    (backfill || counts.needsImageAccess(visionEnabled = gemmaReady))
                semanticGrant.set(if (manualSemantic) run else null)
                imageGrant.set(if (manualImages) run else null)
                _isPaused.value = false
            }
            refreshCounts()
            wakeWorkersIfAllowed()
            scheduleBackfill()
        }
    }

    fun retryFailed() {
        val mode = textMode
        scope.launch {
            _state.update { it.copy(lastError = null) }
            ftsStore.resetFailedToPending(mode)
            refreshCounts()
            wakeWorkersIfAllowed()
        }
    }

    fun clearImageCache() {
        scope.launch {
            imageProcessor.clearCache()
            refreshCounts()
            wakeWorkersIfAllowed()
        }
    }

    fun startModelDownload() {
        modelManager.startDownload {
            if (canRunSemanticIndexing()) {
                wakeSemanticWorkers()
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
            if (!textMode.isFast) semanticGrant.set(null)
            modelManager.deleteDownloadedModel()
            refreshCounts()
        }
    }

    fun clearAllIndexes() = synchronized(publicationLock) {
        resetIndexes(store.recordStoreGeneration())
        scheduleBackfill()
    }

    // A process death can lose the post-commit clear notification. Never trust
    // a previous database's watermark, even if the replacement has more rows.
    private fun reconcileGeneration() {
        val generation = store.recordStoreGeneration()
        if (ftsStore.watermark("recordGeneration") != generation) resetIndexes(generation)
    }

    private fun resetIndexes(generation: Long) {
        synchronized(controls) {
            commandVersion++
            semanticGrant.set(null)
            imageGrant.set(null)
        }
        vectorWriter.clear()
        imageProcessor.clearCache()
        // A crash before this acknowledgement must repeat the entire reset.
        ftsStore.acknowledge("recordGeneration", generation)
        contentVersion.incrementAndGet()
        refreshCounts()
    }

    fun onRecordsPersisted(records: List<UniversalRecord>) {
        if (records.isEmpty()) return
        // The stored changeId is the durable queue. Notifications can be lost or reordered.
        try {
            if (indexChangePage()) backfillChannel.trySend(Unit)
        } catch (failure: Exception) {
            backfillChannel.trySend(Unit)
            throw failure
        }
    }

    private fun indexChangePage(): Boolean = synchronized(publicationLock) {
        reconcileGeneration()
        val after = ftsStore.watermark("recordChanges")
        val records = store.boxFor(UniversalRecord::class.java)
            .query(UniversalRecord_.changeId.greater(after)).order(UniversalRecord_.changeId)
            .build().use { it.find(0L, BACKFILL_CHUNK_SIZE.toLong()) }
        if (records.isEmpty()) return false
        publish(records)
        ftsStore.acknowledge("recordChanges", records.last().changeId)
        return records.size == BACKFILL_CHUNK_SIZE
    }

    // One resumable pass upgrades existing rows (including stale OCR URLs). All subsequent
    // mutations use the indexed change cursor. No full ID set or body scan on resume.
    private fun indexLegacyPage(): Boolean = synchronized(publicationLock) {
        reconcileGeneration()
        val before = ftsStore.watermark("legacyBefore")
        if (before == -1L) return false
        val bound = if (before == 0L) Long.MAX_VALUE else before
        val records = store.boxFor(UniversalRecord::class.java)
            .query(legacyIndexRows(bound))
            .orderDesc(UniversalRecord_.id).build().use { it.find(0L, BACKFILL_CHUNK_SIZE.toLong()) }
        if (records.isNotEmpty()) publish(records)
        val more = records.size == BACKFILL_CHUNK_SIZE
        ftsStore.acknowledge("legacyBefore", if (more) records.last().id else -1L)
        return more
    }

    private fun publish(records: List<UniversalRecord>) {
        vectorWriter.upsertRecords(records.map(::toTextInput))
        contentVersion.incrementAndGet()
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

            do {
                awaitIfPaused()
            } while (indexChangePage())
            do {
                awaitIfPaused()
            } while (indexLegacyPage())

            if (!ftsStore.isTextChunkMigrationDone()) {
                migrateLegacyLongTextRecords(recordBox)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Backfill failed", t)
        } finally {
            isBackfillingFlag.set(false)
            finishManualIfDrained()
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
                vectorWriter.migrateLegacyRecords(toReindex)
                refreshCounts()
                wakeWorkersIfAllowed()
            }
        }
        ftsStore.markTextChunkMigrationDone()
    }

    private fun needsBackfill(through: Long) =
        ftsStore.watermark("recordChanges") < through || ftsStore.watermark("legacyBefore") != -1L

    private fun releaseImagePermissionIfIdle(
        visionEnabled: Boolean = gemmaReady && canRunSemanticIndexing()
    ) {
        val grant = imageGrant.get() ?: return
        if (!needsBackfill(grant.through) &&
            !ftsStore.hasPendingImageAccess(grant.through, visionEnabled && !grant.visionFailed)
        ) {
            imageGrant.compareAndSet(grant, null)
        }
    }

    private fun finishManualIfDrained() {
        releaseImagePermissionIfIdle()
        val grant = semanticGrant.get() ?: return
        if (isBackfillingFlag.get() || needsBackfill(grant.through)) return
        val remaining = ftsStore.getIndexingCounts(textMode)
        if ((remaining.pendingText == 0 || (!textMode.isFast && grant.visionFailed)) &&
            (!gemmaReady || grant.visionFailed || remaining.pendingImageVec == 0)
        ) {
            semanticGrant.compareAndSet(grant, null)
        }
    }

    private suspend fun indexText(mode: TextIndexMode) {
        val box = store.boxFor(UniversalRecord::class.java)
        runTextPipeline(
            batchSize = if (mode.isFast) 16 else TEXT_INFERENCE_BATCH,
            allowed = { textMode == mode && canRunSemanticIndexing() },
            nextPage = { before -> ftsStore.nextTextPage(before, TEXT_PAGE_SIZE, mode) },
            prepare = { page ->
                val records = box.get(page.keys.toList()).associateBy { it.id }
                val docs = page.map { (id, hash) ->
                    val record = records[id] ?: return@map TextIndexDocument(id, hash, "", "")
                    val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
                    val body = buildSearchableBody(record, metadata)
                    val chunks = if (mode.isFast) TextChunker.chunk(body, overlap = 32) else TextChunker.chunk(body)
                    TextIndexDocument(id, hash, recordDisplayTitle(record, metadata), body, chunks)
                }
                val tasks = ftsStore.prepareTextPage(docs, mode)
                if (mode.isFast) tasks.sortedBy { it.input.text.length + it.input.title.length } else tasks
            },
            infer = if (mode.isFast) fastEncoder::embedDocuments else modelManager::embedDocuments,
            persist = { results ->
                vectorWriter.writeText(results, mode)
                progressUpdates.trySend(Unit)
            }
        )
    }

    private suspend fun runFastLoop() {
        if (!textMode.isFast || !canRunSemanticIndexing()) return
        val run = semanticGrant.get()
        try {
            while (textMode.isFast && canRunSemanticIndexing() &&
                ftsStore.nextPendingTextRecordIds(1, TextIndexMode.FAST).isNotEmpty()
            ) {
                isFastRunningFlag.set(true)
                refreshCounts()
                indexText(TextIndexMode.FAST)
            }
            finishManualIfDrained()
        } catch (t: Throwable) {
            Log.e(TAG, "BGE indexing failed", t)
            fastEncoder.release()
            if (textMode.isFast) {
                semanticGrant.compareAndSet(run, null)
                releaseImagePermissionIfIdle()
                _state.update { it.copy(lastError = "BGE · ${t.message ?: t.javaClass.simpleName}") }
            }
        } finally {
            isFastRunningFlag.set(false)
            wakeVisionIfAllowed()
            flushVectorsIfIdle()
            refreshCounts()
        }
    }

    // BGE uses CPU independently. Only Gemma text must serialize with visual embeddings.
    private fun qualityTextPending() = !textMode.isFast && ftsStore.nextPendingTextRecordIds(1).isNotEmpty()

    private fun cpuVisionDeferred() = deferCpuVision(
        textMode, backendModeFlow.value, modelManager.activeBackend,
        isFastRunningFlag.get(), isDownloadRunningFlag.get()
    )

    private fun wakeVisionIfAllowed() {
        if (gemmaReady && canRunSemanticIndexing() && !isTextRunningFlag.get() && !cpuVisionDeferred()) {
            gpuWakeChannel.trySend(Unit)
        }
    }

    private suspend fun runGpuLoop() {
        val run = semanticGrant.get() ?: imageGrant.get()
        try {
            if (!canRunSemanticIndexing() || !gemmaReady || cpuVisionDeferred()) return
            if (!qualityTextPending() && ftsStore.nextPendingVectorImages(1).isEmpty()) {
                finishManualIfDrained()
                return
            }

            _state.update { it.copy(isModelInitializing = true) }
            val modelReady = modelManager.ensureInitialized()
            _state.update {
                it.copy(
                    isModelInitializing = false,
                    activeBackend = modelManager.activeBackend,
                    lastError = if (!modelReady) modelManager.lastInitError else if (textMode.isFast) it.lastError else null
                )
            }
            if (!modelReady || !canRunSemanticIndexing()) {
                if (!modelReady) run?.visionFailed = true
                finishManualIfDrained()
                return
            }

            while (canRunSemanticIndexing() && gemmaReady && !cpuVisionDeferred()) {
                if (qualityTextPending()) {
                    isTextRunningFlag.set(true)
                    isImageVecRunningFlag.set(false)
                    refreshCounts()
                    indexText(TextIndexMode.QUALITY)
                    // Recheck the head for records captured while paging through the backlog.
                    continue
                }

                isTextRunningFlag.set(false)
                val generation = imageProcessor.cacheGeneration
                val readyImages = ftsStore.nextPendingVectorImages(IMAGE_VEC_BATCH_SIZE)
                if (readyImages.isEmpty()) break
                isImageVecRunningFlag.set(true)
                progressUpdates.trySend(Unit)
                for (task in readyImages) {
                    if (!canRunSemanticIndexing() || !gemmaReady || qualityTextPending() || cpuVisionDeferred()) break
                    // Re-downloading an evicted file is subject to the same Wi-Fi/manual
                    // policy as its initial download. Cached images work offline.
                    imageProcessor.withImage(
                        task.imageUrl,
                        generation = generation,
                        allowed = { canRunSemanticIndexing() && task.changeId <= allowedImageChange() },
                        onDownloadDeferred = {
                            if (canRunSemanticIndexing()) {
                                ftsStore.markImageDownloaded(task.imageId, IndexStatus.PENDING)
                                if (canRunImageDownloadAndOcr()) downloadWakeChannel.trySend(Unit)
                            }
                        }
                    ) { file ->
                        if (!canRunSemanticIndexing() || !gemmaReady) return@withImage
                        val vector = file?.let { imageProcessor.embedImage(it, generation, modelManager::embedImage) }
                        if (generation != imageProcessor.cacheGeneration) return@withImage
                        if (file != null && vector == null && (!canRunSemanticIndexing() || !gemmaReady || modelManager.downloadState.value.status != ModelDownloadStatus.READY)) {
                            return@withImage
                        }
                        vectorWriter.writeImage(task.imageId, vector)
                        progressUpdates.trySend(Unit)
                    }
                }
            }

            finishManualIfDrained()
        } catch (t: Throwable) {
            Log.e(TAG, "GPU indexing worker error", t)
            run?.visionFailed = true
            finishManualIfDrained()
            _state.update {
                it.copy(
                    isModelInitializing = false,
                    lastError = t.message ?: t.javaClass.simpleName
                )
            }
        } finally {
            isTextRunningFlag.set(false)
            isImageVecRunningFlag.set(false)
            releaseImagePermissionIfIdle()
            flushVectorsIfIdle()
            refreshCounts()
        }
    }

    // Downloads may wake the GPU one image at a time. Let the last active worker
    // publish the final snapshot instead of saving after every network response.
    private fun flushVectorsIfIdle() {
        if (isTextRunningFlag.get() || isFastRunningFlag.get() ||
            isImageVecRunningFlag.get() || isDownloadRunningFlag.get() || isBackfillingFlag.get()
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
            val generation = imageProcessor.cacheGeneration
            runImagePipeline(
                window = IMAGE_WINDOW,
                allowed = { generation == imageProcessor.cacheGeneration && canRunImageDownloadAndOcr() },
                pending = { ftsStore.nextPendingDownloadOrOcrImages(it, allowedImageChange()) }
            ) { tasks ->
                val newest = tasks.maxOf { it.changeId }
                imageProcessor.withImage(
                    tasks.first().imageUrl, { newest <= allowedImageChange() }, generation = generation
                ) { file ->
                    for (task in tasks) {
                        if (file == null || task.downloadStatus != IndexStatus.DONE) {
                            ftsStore.markImageDownloaded(
                                task.imageId, if (file == null) IndexStatus.FAILED else IndexStatus.DONE
                            )
                        }
                    }
                    progressUpdates.trySend(Unit)
                    if (file == null) return@withImage
                    wakeVisionIfAllowed()
                    val ocrTasks = tasks.filter { it.ocrStatus == IndexStatus.PENDING }
                    if (ocrTasks.isEmpty() || !canRunImageDownloadAndOcr()) return@withImage
                    val cached = imageProcessor.cachedOcrText(file)
                    val text = if (cached != null) cached else ocrSemaphore.withPermit {
                        if (!canRunImageDownloadAndOcr()) return@withImage
                        imageProcessor.extractOcrText(file, generation)
                    }
                    if (generation != imageProcessor.cacheGeneration) return@withImage
                    val status = if (text == null) IndexStatus.FAILED else IndexStatus.DONE
                    ftsStore.commitOcr(ocrTasks.map { OcrUpdate(it.imageId, it.recordId, text, status) }, deferRefresh = true)
                    progressUpdates.trySend(Unit)
                }
            }
            publishOcrProgress()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            Log.e(TAG, "Image download/OCR pool error", t)
            _state.update {
                it.copy(lastError = t.message ?: t.javaClass.simpleName)
            }
        } finally {
            isDownloadRunningFlag.set(false)
            progressUpdates.trySend(Unit)
            wakeVisionIfAllowed()
            flushVectorsIfIdle()
            finishManualIfDrained()
            refreshCounts()
        }
    }

    @Synchronized
    private fun refreshCounts() {
        val mode = textMode
        val counts = ftsStore.getIndexingCounts(mode)
        _state.update {
            val semanticAllowed = canRunSemanticIndexing()
            val imageAllowed = canRunImageDownloadAndOcr()
            it.copy(
                textMode = mode,
                contentVersion = contentVersion.get(),
                vectorAvailable = UsearchNative.available,
                isPaused = _isPaused.value,
                autoIndexMode = autoIndexModeFlow.value,
                isCharging = isChargingFlow.value,
                isManualSemanticIndexing = semanticGrant.get() != null,
                imageAutoIndexMode = imageAutoIndexModeFlow.value,
                isWifiConnected = isWifiConnectedFlow.value,
                isManualImageIndexing = imageGrant.get() != null,
                isTextRunning = semanticAllowed && (if (mode.isFast) isFastRunningFlag.get() else isTextRunningFlag.get()),
                isDownloadRunning = imageAllowed && isDownloadRunningFlag.get(),
                isImageVecRunning = semanticAllowed && isImageVecRunningFlag.get(),
                isCpuVisionDeferred = semanticAllowed && cpuVisionDeferred(),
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
                pendingImageCount = counts.pendingImages,
                failedImageCount = counts.failedImages,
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
            sourceApp = RecordContentPolicy.sourceApp(record),
            changeId = record.changeId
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
            textModeFlow: StateFlow<TextIndexMode> = RecordSettings.textIndexMode,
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
                textModeFlow = textModeFlow,
                imageCacheLimitBytesFlow = imageCacheLimitBytesFlow
            )
        }
    }
}
