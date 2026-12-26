package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.UniversalRecord

/** Backwards-compatible delegate over generic DeferredVisitCorrelator for existing Reddit callers/tests. */
internal fun hasRedditPostBody(record: UniversalRecord): Boolean = hasCompleteDeferredBody(record)

internal class RedditPostHistory(
    private val history: RecordSnapshotStorage,
    private val beforeAppend: (UniversalRecord) -> Unit
) {
    private val correlator = DeferredVisitCorrelator(history, beforeAppend, legacyRedditFallback = true)

    fun accept(rawId: Long, records: List<UniversalRecord>, visits: List<RedditReadVisit>, now: Long) {
        correlator.accept(
            rawId = rawId,
            records = records,
            visits = visits.map { DeferredReadVisit("reddit", it.postId, it.token, it.captureTime) },
            now = now
        )
    }
}
