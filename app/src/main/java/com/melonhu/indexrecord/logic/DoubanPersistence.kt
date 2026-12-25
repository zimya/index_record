package com.melonhu.indexrecord.logic

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.UniversalRecord

private fun metadata(record: UniversalRecord): JsonObject = JsonParser.parseString(record.extraMetadata).asJsonObject
private fun JsonObject.text(key: String): String = get(key)?.asString ?: ""

internal class DoubanPersistence : PlatformPersistence {
    private val titles = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 2048
    }

    @Synchronized
    private fun titleFor(subjectId: String): String = titles[subjectId].orEmpty()

    @Synchronized
    private fun rememberTitle(subjectId: String, title: String) {
        if (subjectId.isNotBlank() && title.isNotBlank()) titles[subjectId] = title
    }

    @Synchronized
    fun clearCache() {
        titles.clear()
    }

    override fun completeChunk(records: List<UniversalRecord>, repository: RecordRepository) {
        // First pass: register all subject titles in this chunk before completing interests
        // so interest-before-subject ordering within the same chunk still resolves titles.
        for (record in records) {
            if (record.recordType == "subject") {
                runCatching {
                    val id = metadata(record).text("subject_id")
                    rememberTitle(id, record.title)
                }
            }
        }
        for (record in records) {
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
        val subjectType = meta.text("subject_type")
        val subjectId = meta.text("subject_id")
        val label = interestLabel(subjectType)
        record.title = "$label：$title"
        meta.addProperty("subject_title", title)
        updateInterestStdTitle(meta, subjectType, subjectId, title, label)
        record.extraMetadata = meta.toString()
    }

    private fun updateInterestStdTitle(
        meta: JsonObject,
        subjectType: String,
        subjectId: String,
        title: String,
        label: String
    ): Boolean {
        val std = meta.getAsJsonObject("_std") ?: return false
        var changed = false
        val oldGroup = std.get("group_title")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (oldGroup != title) {
            std.addProperty("group_title", title)
            changed = true
        }
        if (subjectId.isNotBlank()) {
            val existingRef = std.getAsJsonObject("ref_target")
            val oldRefTitle = existingRef?.get("title")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (existingRef == null || oldRefTitle != title) {
                val ref = existingRef?.deepCopy() ?: JsonObject()
                ref.addProperty("recordType", "subject")
                ref.addProperty("platformId", "douban_${subjectType.ifBlank { "movie" }}_$subjectId")
                ref.addProperty("title", title)
                ref.addProperty("subtitle", label)
                std.add("ref_target", ref)
                changed = true
            }
        }
        return changed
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
            val title = meta.text("subject_title").ifBlank {
                if (record.recordType == "subject") record.title else ""
            }
            val type = meta.text("subject_type").ifBlank { "movie" }
            if (id.isBlank() || title.isBlank()) return
            rememberTitle(id, title)
            val label = interestLabel(type)
            val expectedTitle = "$label：$title"
            for (interest in repository.children("douban_${type}_${id}")) {
                if (interest.platform != "douban" || interest.recordType != "interest") continue
                val iMeta = runCatching { metadata(interest) }.getOrElse { JsonObject() }
                var changed = false
                if (interest.title != expectedTitle) {
                    interest.title = expectedTitle
                    changed = true
                }
                if (iMeta.text("subject_title") != title) {
                    iMeta.addProperty("subject_title", title)
                    changed = true
                }
                if (updateInterestStdTitle(iMeta, type, id, title, label)) {
                    changed = true
                }
                if (changed) {
                    interest.extraMetadata = iMeta.toString()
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
