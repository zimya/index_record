package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import com.melonhu.indexrecord.viewmodel.shouldRefreshSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchIndexingStateTest {

    private val readyModel = ModelDownloadState(status = ModelDownloadStatus.READY)

    @Test
    fun activeQueryRefreshesOnSwitchFirstHitAndCompletionButNotEveryBatch() {
        val text = setOf(SearchMatchSource.TEXT_SEMANTIC)
        val ocr = setOf(SearchMatchSource.OCR_EXACT)
        val visual = setOf(SearchMatchSource.IMAGE_VISUAL)
        val old = SearchIndexingState(pendingTextCount = 96, pendingOcrCount = 20)
        val fast = old.copy(textMode = TextIndexMode.FAST)
        val first = fast.copy(doneTextCount = 16, pendingTextCount = 80)
        val next = first.copy(doneTextCount = 32, pendingTextCount = 64)
        val done = next.copy(doneTextCount = 96, pendingTextCount = 0)
        assertTrue(fast.shouldRefreshSearch(old, text))
        assertFalse(fast.shouldRefreshSearch(old, ocr))
        assertTrue(first.shouldRefreshSearch(fast, text))
        assertFalse(next.shouldRefreshSearch(first, text))
        assertTrue(done.shouldRefreshSearch(next, text))
        assertFalse(done.shouldRefreshSearch(next, visual))
        assertTrue(done.copy(doneOcrCount = 20, pendingOcrCount = 0).shouldRefreshSearch(done, ocr))
        val gemma = done.copy(modelDownloadState = readyModel)
        assertFalse(gemma.shouldRefreshSearch(done, text))
        assertTrue(gemma.shouldRefreshSearch(done, visual))
        assertTrue(gemma.copy(doneImageVecCount = 1).shouldRefreshSearch(gemma, visual))
    }

    @Test
    fun defaultStateIsAutoIndexOffAndCannotRunSemantic() {
        val state = SearchIndexingState(
            modelDownloadState = readyModel,
            pendingTextCount = 10
        )
        assertFalse(state.isSemanticAutoAllowed)
        assertFalse(state.canRunSemanticNow)
        assertTrue(state.isSemanticWaitingForPolicy)
    }

    @Test
    fun chargingOnlyRespectsChargingAndManualOverride() {
        val unplugged = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.CHARGING_ONLY,
            isCharging = false,
            modelDownloadState = readyModel,
            pendingTextCount = 5
        )
        assertFalse(unplugged.isSemanticAutoAllowed)
        assertFalse(unplugged.canRunSemanticNow)
        assertTrue(unplugged.isSemanticWaitingForPolicy)

        val plugged = unplugged.copy(isCharging = true)
        assertTrue(plugged.isSemanticAutoAllowed)
        assertTrue(plugged.canRunSemanticNow)
        assertFalse(plugged.isSemanticWaitingForPolicy)

        val manual = unplugged.copy(isManualSemanticIndexing = true)
        assertFalse(manual.isSemanticAutoAllowed)
        assertTrue(manual.canRunSemanticNow)
        assertFalse(manual.isSemanticWaitingForPolicy)

        val pausedWhilePlugged = plugged.copy(isPaused = true)
        assertFalse(pausedWhilePlugged.canRunSemanticNow)
        assertFalse(pausedWhilePlugged.isSemanticWaitingForPolicy)
    }

    @Test
    fun waitingForPolicyRequiresReadyModelAndPendingSemanticWork() {
        val noModel = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.OFF,
            modelDownloadState = ModelDownloadState(status = ModelDownloadStatus.NOT_DOWNLOADED),
            pendingTextCount = 10
        )
        assertFalse(noModel.isSemanticWaitingForPolicy)

        val nothingPending = SearchIndexingState(
            autoIndexMode = SemanticAutoIndexMode.OFF,
            modelDownloadState = readyModel,
            pendingTextCount = 0,
            pendingImageVecCount = 0
        )
        assertFalse(nothingPending.isSemanticWaitingForPolicy)

        val onlyImagePending = nothingPending.copy(pendingImageVecCount = 3)
        assertTrue(onlyImagePending.isSemanticWaitingForPolicy)
    }

    @Test
    fun imageAutoIndexPolicyRespectsWifiAndManualOverride() {
        val defaultOff = SearchIndexingState(pendingDownloadCount = 4)
        assertFalse(defaultOff.isImageAutoAllowed)
        assertFalse(defaultOff.canRunImageNow)
        assertTrue(defaultOff.isImageWaitingForPolicy)
        assertTrue(defaultOff.isAnyWaitingForPolicy)

        val wifiOnlyDisconnected = SearchIndexingState(
            imageAutoIndexMode = ImageAutoIndexMode.WIFI_ONLY,
            isWifiConnected = false,
            pendingOcrCount = 2
        )
        assertFalse(wifiOnlyDisconnected.isImageAutoAllowed)
        assertFalse(wifiOnlyDisconnected.canRunImageNow)
        assertTrue(wifiOnlyDisconnected.isImageWaitingForPolicy)

        val wifiOnlyConnected = wifiOnlyDisconnected.copy(isWifiConnected = true)
        assertTrue(wifiOnlyConnected.isImageAutoAllowed)
        assertTrue(wifiOnlyConnected.canRunImageNow)
        assertFalse(wifiOnlyConnected.isImageWaitingForPolicy)

        val manualImage = wifiOnlyDisconnected.copy(isManualImageIndexing = true)
        assertFalse(manualImage.isImageAutoAllowed)
        assertTrue(manualImage.canRunImageNow)
        assertFalse(manualImage.isImageWaitingForPolicy)
    }

    @Test
    fun fastDownloadsDoNotHideQueuedOrFailedOcr() {
        val state = SearchIndexingState(
            totalDownloadCount = 10,
            doneDownloadCount = 9,
            failedDownloadCount = 1,
            pendingOcrCount = 4,
            doneOcrCount = 4
        )
        assertEquals(4, state.pendingTotalCount)
        assertEquals(6, state.finishedImageCount)
        assertEquals(2, state.failedImageCount)
        assertEquals(60f, state.overallProgressPercent, 0.01f)
        assertEquals(4, state.copy(pendingDownloadCount = 3, doneDownloadCount = 6).pendingTotalCount)
    }
}
