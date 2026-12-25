package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.RelatedTargetState
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.inCaptureRole
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.presentation.resolveReferenceTarget
import io.objectbox.BoxStore
import kotlinx.coroutines.flow.Flow

internal data class RelatedContent(
    val relation: RecordRelation,
    val record: DetailRecord?,
    val isReference: Boolean = false
) {
    val targetState: RelatedTargetState
        get() = when {
            record == null -> RelatedTargetState.MISSING
            isReference -> RelatedTargetState.REFERENCE_ONLY
            else -> RelatedTargetState.RECORDED
        }
}

internal class RecordDetailSnapshot(
    val record: DetailRecord,
    comments: List<DetailRecord> = emptyList(),
    val related: RelatedContent? = null,
    val rootRecord: DetailRecord? = null
) {
    val comments: List<DetailRecord> = immutableList(comments)
}

/** Delegates to unified RecordGraphRepository; publishes one complete transaction-consistent snapshot. */
internal class RecordDetailRepository(private val store: BoxStore = ObjectBox.store) {
    private val graph = RecordGraphRepository(store)
    fun observe(record: UniversalRecord): Flow<Result<RecordDetailSnapshot>> =
        graph.observeStandardDetail(record)
}

internal fun assembleRecordDetailSnapshot(
    seed: UniversalRecord,
    find: (RecordIdentity) -> UniversalRecord?,
    comments: (UniversalRecord) -> List<UniversalRecord>
): RecordDetailSnapshot {
    val captured = find(seed.identity) ?: seed
    // Preserve the entry's capture role when multiple storage IDs map to the same canonical identity.
    val hasMultiRole = seed.identity.storageIds().size > 1 ||
        (!captured.canonicalId.isNullOrBlank() && captured.platformId != seed.platformId)
    val current = if (hasMultiRole) captured.inCaptureRole(seed) else captured.copy()
    val relation = current.directRelation()
    val related = relation?.let {
        val target = find(it.target)
        val reference = if (target == null) resolveReferenceTarget(current, it) else null
        RelatedContent(it, (target ?: reference)?.toDetailRecord(), isReference = reference != null)
    }
    val rootRecord = resolveRootRecord(current, related, find)
    return RecordDetailSnapshot(current.toDetailRecord(), comments(current).map { it.toDetailRecord() }, related, rootRecord)
}

private fun resolveRootRecord(
    current: UniversalRecord,
    related: RelatedContent?,
    find: (RecordIdentity) -> UniversalRecord?
): DetailRecord? {
    if (current.recordType != "comment") return related?.record

    val declaredRootId = resolveDeclaredRootId(current)
    if (!declaredRootId.isNullOrBlank()) {
        find(RecordIdentity.of(current.platform, declaredRootId))?.let { return it.toDetailRecord() }
    }

    var cursor: DetailRecord? = related?.record
    val visited = HashSet<RecordIdentity>().apply { add(current.identity) }
    var depth = 0
    while (cursor != null && depth < 16) {
        if (cursor.recordType != "comment") return cursor
        if (!visited.add(cursor.identity)) return null
        val nextTarget = cursor.directRelation()?.target ?: return null
        cursor = find(nextTarget)?.toDetailRecord()
        depth++
    }
    return cursor?.takeIf { it.recordType != "comment" }
}
