package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.UniversalRecord

internal class MemoryRecordRepository : RecordRepository {
    val rows = linkedMapOf<String, UniversalRecord>()
    val writes = mutableListOf<String>()
    var failOnPut = false
    var failOnWrite: Int? = null
    val reads = mutableListOf<String>()
    override fun find(platformId: String): UniversalRecord? {
        reads.add(platformId)
        return rows[platformId]?.copy()
    }
    override fun children(parentId: String) = rows.values.filter { it.parentId == parentId }.map { it.copy() }
    override fun unboundZhihuAnswers() = rows.values.filter {
        it.platform == "zhihu" && it.recordType == "answer" && it.parentId.isBlank()
    }.map { it.copy() }
    override fun findIds(platformIds: List<String>) = rows.values.filter { it.platformId in platformIds }.map { it.copy() }
    override fun put(record: UniversalRecord) {
        check(!failOnPut && writes.size + 1 != failOnWrite) { "injected write failure" }
        if (record.id == 0L) record.id = (rows.size + 1).toLong()
        rows[record.platformId] = record.copy()
        writes.add(record.platformId)
    }
}
