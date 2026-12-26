package com.melonhu.indexrecord.logic

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.PendingRecordSnapshot
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.encodeSnapshotRecord
import com.melonhu.indexrecord.data.model.recordSnapshot
import com.melonhu.indexrecord.data.model.toRecord
import com.melonhu.indexrecord.data.model.toSnapshot
import java.security.MessageDigest
import kotlin.math.abs

internal const val REDDIT_VISIT_KEY_PREFIX = "reddit-visit:"
internal const val REDDIT_LEGACY_VISIT_WINDOW = 30_000L
private const val CONTENT_BEFORE_VISIT = 30_000L
private const val CONTENT_AFTER_VISIT = 120_000L

internal data class DeferredReadVisit(
    val platform: String,
    val postId: String,
    val token: String?,
    val captureTime: Long
)

/**
 * Checks whether a captured record represents a complete content body eligible for deferred visit
 * correlation. Reads declarative `_std.body_complete` first, with legacy Reddit key fallback.
 */
internal fun hasCompleteDeferredBody(record: UniversalRecord): Boolean = runCatching {
    val meta = JsonParser.parseString(record.extraMetadata).asJsonObject
    val stdComplete = meta.getAsJsonObject("_std")?.get("body_complete")
    if (stdComplete != null && stdComplete.isJsonPrimitive && stdComplete.asJsonPrimitive.isBoolean) {
        return stdComplete.asBoolean
    }
    meta.get("body_complete")?.asBoolean == true || meta.get("media_complete")?.asBoolean == true
}.getOrDefault(false)

internal fun isDeferredVisitRecord(record: UniversalRecord): Boolean {
    val declared = runCatching {
        if (!record.extraMetadata.contains("\"_std\"")) null
        else JsonParser.parseString(record.extraMetadata).asJsonObject
            .getAsJsonObject("_std")
            ?.get("visit_mode")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
    }.getOrNull()
    if (declared != null) return declared.equals("DEFERRED_CORRELATE", ignoreCase = true)
    return false
}

/**
 * Platform-agnostic deferred visit correlator.
 * Pairs body candidate captures with real read-visit events within a bounded time window
 * ([-30s, +120s]) so platforms whose detail fetch and visit signal arrive in separate requests
 * record exactly one durable RecordSnapshot per genuine read visit.
 */
internal class DeferredVisitCorrelator(
    private val history: RecordSnapshotStorage,
    private val beforeAppend: (UniversalRecord) -> Unit,
    private val onAdmitted: (UniversalRecord) -> Unit = {}
) {
    private fun visitPrefixFor(platform: String): String =
        if (platform == "reddit") REDDIT_VISIT_KEY_PREFIX else "visit:$platform:"

    private fun contentPrefixFor(platform: String): String =
        if (platform == "reddit") "reddit-content:" else "visit-content:$platform:"

    fun accept(rawId: Long, records: List<UniversalRecord>, visits: List<DeferredReadVisit>, now: Long, eventId: String? = null) {
        prunePendingHistory(history, now)
        val candidates = records.filter { isDeferredCandidate(it) }
        for ((index, record) in candidates.withIndex()) {
            if (!hasCompleteDeferredBody(record) || record.captureTime < now - PENDING_HISTORY_TTL_MILLIS) continue
            val key = "${contentPrefixFor(record.platform)}${eventId ?: rawId}:${record.platformId}:$index"
            val identity = RecordIdentity.of(record.platform, record.platformId, record.canonicalId)
            if (!history.hasDeferredVisitSource(identity, key) && history.findPending(key) == null) {
                history.putPending(
                    PendingRecordSnapshot(
                        key = key,
                        platformId = record.platformId,
                        captureTime = record.captureTime,
                        recordJson = encodeSnapshotRecord(record),
                        createdAt = minOf(now, record.captureTime)
                    )
                )
            }
        }
        for (visit in visits) {
            if (visit.captureTime < now - PENDING_HISTORY_TTL_MILLIS) continue
            val key = visitKey(visit)
            if (history.findDeferredVisit(key) == null && history.findPending(key) == null) {
                history.putPending(
                    PendingRecordSnapshot(
                        key = key,
                        platformId = visit.postId,
                        captureTime = visit.captureTime,
                        createdAt = minOf(now, visit.captureTime)
                    )
                )
            }
        }
        val targets = (candidates.map { it.platform to it.platformId } + visits.map { it.platform to it.postId }).distinct()
        for ((platform, postId) in targets) {
            release(platform, postId)
        }
        prunePendingHistory(history, now)
    }

    private fun isDeferredCandidate(record: UniversalRecord): Boolean {
        val declared = runCatching {
            if (!record.extraMetadata.contains("\"_std\"")) null
            else JsonParser.parseString(record.extraMetadata).asJsonObject
                .getAsJsonObject("_std")
                ?.get("visit_mode")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
        }.getOrNull()
        if (declared != null) return declared.equals("DEFERRED_CORRELATE", ignoreCase = true)
        return record.platform == "reddit" && record.recordType == "post"
    }

    private fun visitKey(visit: DeferredReadVisit): String {
        val prefix = "${visitPrefixFor(visit.platform)}${visit.postId}:"
        visit.token?.let { token ->
            val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return "${prefix}token:$digest"
        }
        val identity = RecordIdentity.of(visit.platform, visit.postId)
        val previous = history.pendingFor(identity).filter { it.key.startsWith(prefix) }
            .map { it.key to it.captureTime } + history.deferredVisitsNear(identity, visitPrefixFor(visit.platform), visit.captureTime)
            .map { it.key.substringBefore(":source:") to it.captureTime }
        return previous.filter { abs(visit.captureTime - it.second) <= REDDIT_LEGACY_VISIT_WINDOW }
            .minByOrNull { abs(visit.captureTime - it.second) }?.first
            ?: "${prefix}legacy:${visit.captureTime}"
    }

    private fun release(platform: String, postId: String) {
        val visitPrefix = visitPrefixFor(platform)
        val pending = history.pendingFor(RecordIdentity.of(platform, postId))
        val visits = pending.filter { it.key.startsWith(visitPrefix) }.sortedBy { it.captureTime }
        val sources = pending.filterNot { it.key.startsWith(visitPrefix) }.toMutableList()
        sources.filterNot { hasCompleteDeferredBody(it.toSnapshot().toRecord()) }.forEach {
            history.removePending(it)
            sources.remove(it)
        }
        val remaining = visits.toMutableList()
        while (remaining.isNotEmpty() && sources.isNotEmpty()) {
            val pair = remaining.asSequence().flatMap { visit -> sources.asSequence().map { source -> visit to source } }
                .filter { (visit, source) ->
                    source.captureTime >= visit.captureTime - CONTENT_BEFORE_VISIT &&
                        source.captureTime <= visit.captureTime + CONTENT_AFTER_VISIT
                }.minByOrNull { (visit, source) -> abs(source.captureTime - visit.captureTime) } ?: break
            val (visit, source) = pair
            val captured = source.toSnapshot().toRecord().copy(captureTime = visit.captureTime)
            if (history.findDeferredVisit(visit.key) == null) {
                beforeAppend(captured)
                history.append(recordSnapshot("${visit.key}:source:${source.key}", captured))
                onAdmitted(captured)
            }
            history.removePending(visit)
            history.removePending(source)
            remaining.remove(visit)
            sources.remove(source)
        }
    }
}
