package com.melonhu.indexrecord.data.model

import com.google.gson.JsonParser
import com.melonhu.indexrecord.legacy.LegacyRecordCompat

internal enum class RecordIdentityKind { CONTENT, POST, COMMENT }

/** Storage IDs may describe capture roles; identity describes the actual platform content. */
internal data class RecordIdentity(val platform: String, val contentId: String) {
    val kind: RecordIdentityKind
        get() = LegacyRecordCompat.inferLegacyIdentityKind(platform, contentId)

    fun storageIds(): Set<String> =
        LegacyRecordCompat.inferLegacyStorageIds(platform, contentId)

    companion object {
        fun contentIdOf(platform: String, platformId: String, canonicalId: String? = null): String {
            canonicalId?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
            return LegacyRecordCompat.inferLegacyCanonicalId(platform, platformId)
        }

        fun of(platform: String, platformId: String, canonicalId: String? = null): RecordIdentity =
            RecordIdentity(platform, contentIdOf(platform, platformId, canonicalId))
    }
}

internal val RecordContent.identity: RecordIdentity
    get() {
        val explicitCanonical = canonicalId?.takeIf { it.isNotBlank() } ?: runCatching {
            if (!extraMetadata.contains("\"_std\"")) null
            else JsonParser.parseString(extraMetadata).asJsonObject
                .getAsJsonObject("_std")
                ?.get("canonical_id")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
        return RecordIdentity.of(platform, platformId, explicitCanonical)
    }

private val captureOrder = compareBy<UniversalRecord> { it.captureTime }
    .thenBy { it.publishTime }.thenBy { it.platformId }

/** Newest content wins. An absent relation in one capture role does not retract a captured relation edge. */
internal fun resolveRecordIdentity(records: List<UniversalRecord>): UniversalRecord? {
    val latest = records.maxWithOrNull(captureOrder) ?: return null
    val relation = if (latest.parentId.isBlank() && records.size > 1) {
        records.filter { it.parentId.isNotBlank() }.maxWithOrNull(captureOrder)?.parentId.orEmpty()
    } else latest.parentId
    return latest.copy(parentId = relation)
}

internal fun distinctRecordIdentities(records: List<UniversalRecord>): List<UniversalRecord> =
    records.groupBy { it.identity }.values.mapNotNull(::resolveRecordIdentity)

/** Content can be refreshed across roles without changing a list member's storage/navigation role. */
internal fun UniversalRecord.inCaptureRole(role: UniversalRecord): UniversalRecord =
    copy(id = role.id, platformId = role.platformId, recordType = role.recordType)

internal fun refreshCaptureRoles(
    members: List<UniversalRecord>,
    captures: List<UniversalRecord>
): List<UniversalRecord> {
    val byIdentity = (members + captures).groupBy { it.identity }
    return members.map { member ->
        (resolveRecordIdentity(byIdentity[member.identity].orEmpty()) ?: member).inCaptureRole(member)
    }
}
