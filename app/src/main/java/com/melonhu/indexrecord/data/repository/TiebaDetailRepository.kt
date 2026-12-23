package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.immutableMap
import io.objectbox.BoxStore
import kotlinx.coroutines.flow.Flow

internal class TiebaDetailSnapshot(
    val current: DetailRecord,
    val thread: DetailRecord? = null,
    val floor: DetailRecord? = null,
    floors: List<DetailRecord> = emptyList(),
    repliesByParent: Map<String, List<DetailRecord>> = emptyMap(),
    replies: List<DetailRecord> = emptyList()
) {
    val floors: List<DetailRecord> = immutableList(floors)
    val repliesByParent: Map<String, List<DetailRecord>> =
        immutableMap(repliesByParent.mapValues { immutableList(it.value) })
    val replies: List<DetailRecord> = immutableList(replies)
}

internal typealias ForumThreadSnapshot = TiebaDetailSnapshot

internal class TiebaDetailRepository(private val store: BoxStore = ObjectBox.store) {
    private val graph = RecordGraphRepository(store)
    fun observe(record: DetailRecord): Flow<Result<TiebaDetailSnapshot>> =
        graph.observeForumThread(record)
}

/** Platform-agnostic forum thread snapshot assembly (delegated to RecordGraphRepository). */
internal fun assembleTiebaDetailSnapshot(
    record: UniversalRecord,
    find: (String) -> UniversalRecord?,
    children: (List<String>) -> List<UniversalRecord>
): TiebaDetailSnapshot = assembleForumThreadSnapshot(record, find, children)
