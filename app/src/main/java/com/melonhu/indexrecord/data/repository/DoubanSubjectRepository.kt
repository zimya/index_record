package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.immutableList
import io.objectbox.BoxStore
import kotlinx.coroutines.flow.Flow

internal class DoubanSubjectSnapshot(
    val record: DetailRecord,
    relatedRecords: List<DetailRecord> = emptyList()
) {
    val relatedRecords: List<DetailRecord> = immutableList(relatedRecords)
}

internal typealias CollectionDetailSnapshot = DoubanSubjectSnapshot

internal class DoubanSubjectRepository(private val store: BoxStore = ObjectBox.store) {
    private val graph = RecordGraphRepository(store)
    fun observe(record: UniversalRecord): Flow<Result<DoubanSubjectSnapshot>> =
        graph.observeCollectionDetail(record)
}

/** Platform-agnostic collection snapshot assembly (kept under internal symbol for test compatibility). */
internal fun assembleDoubanSubjectSnapshot(
    record: UniversalRecord,
    findSubject: (String) -> UniversalRecord?,
    findRelated: (String) -> List<UniversalRecord>
): DoubanSubjectSnapshot = assembleCollectionSnapshot(record, findSubject, findRelated)
