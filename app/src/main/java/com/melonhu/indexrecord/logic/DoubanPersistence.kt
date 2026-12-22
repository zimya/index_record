package com.melonhu.indexrecord.logic

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.UniversalRecord

private fun metadata(record: UniversalRecord): JsonObject = JsonParser.parseString(record.extraMetadata).asJsonObject
private fun JsonObject.text(key: String): String = get(key)?.asString ?: ""

internal class DoubanPersistence : PlatformPersistence {
    private val titles = mutableMapOf<String, String>()

    private fun titleFor(subjectId: String): String =
        titles[subjectId] ?: DoubanMergeHelpers.sampleSubjectTitle(subjectId)

    private fun rememberTitle(subjectId: String, title: String) {
        if (subjectId.isNotBlank() && title.isNotBlank()) titles[subjectId] = title
    }

    override fun completeChunk(records: List<UniversalRecord>, repository: RecordRepository) {
        for (record in records) {
            if (record.recordType == "subject") {
                runCatching {
                    val id = metadata(record).text("subject_id")
                    rememberTitle(id, record.title)
                }
            }
            complete(record, repository)
        }
    }

    private fun completeTitleLookup(subjectId: String, subjectType: String, repository: RecordRepository): String {
        val cached = titleFor(subjectId)
        if (cached.isNotBlank()) return cached
        return try {
            val parentId = "douban_${subjectType}_${subjectId}"
            val title = repository.find(parentId)?.title.orEmpty().ifBlank {
                repository.firstChild(parentId)?.let { metadata(it).text("subject_title") }.orEmpty()
            }
            rememberTitle(subjectId, title)
            title
        } catch (_: Exception) { "" }
    }

    private fun applyTitle(record: UniversalRecord, title: String) {
        if (title.isBlank()) return
        val meta = metadata(record)
        record.title = "${interestLabel(meta.text("subject_type"))}：$title"
        meta.addProperty("subject_title", title)
        record.extraMetadata = meta.toString()
    }

    override fun complete(record: UniversalRecord, repository: RecordRepository) {
        if (record.recordType != "interest") return
        try {
            val meta = metadata(record)
            val id = meta.text("subject_id")
            val title = completeTitleLookup(id, meta.text("subject_type"), repository)
                .ifBlank { meta.text("subject_title") }
            rememberTitle(id, title)
            applyTitle(record, title)
        } catch (_: Exception) {}
    }

    override fun mergeExtra(existing: UniversalRecord, incoming: UniversalRecord) {
        if (incoming.recordType == "subject") {
            incoming.extraMetadata = DoubanMergeHelpers.mergeSubjectExtra(existing.extraMetadata, incoming.extraMetadata)
        } else if (incoming.recordType in setOf("topic", "feed") && incoming.platformId.startsWith("douban_group_topic_")) {
            val merged = runCatching { metadata(existing) }.getOrElse { JsonObject() }
            metadata(incoming).entrySet().forEach { (key, value) -> merged.add(key, value) }
            incoming.extraMetadata = merged.toString()
        }
    }

    override fun afterPut(record: UniversalRecord, repository: RecordRepository) {
        try {
            val meta = metadata(record)
            val id = meta.text("subject_id")
            val title = meta.text("subject_title")
            val type = meta.text("subject_type").ifBlank { "movie" }
            if (id.isBlank() || title.isBlank()) return
            rememberTitle(id, title)
            val expectedTitle = "${interestLabel(type)}：$title"
            for (interest in repository.children("douban_${type}_${id}")) {
                if (interest.platform == "douban" && interest.recordType == "interest" && interest.title != expectedTitle) {
                    interest.title = expectedTitle
                    repository.put(interest)
                }
            }
        } catch (_: Exception) {}
    }
}

private fun interestLabel(type: String): String = when (type) {
    "movie" -> "电影短评"
    "book" -> "图书短评"
    "music" -> "音乐短评"
    "game" -> "游戏短评"
    "tv" -> "剧集短评"
    "drama" -> "舞台剧短评"
    else -> "豆瓣短评"
}
