package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.recordSnapshot
import com.melonhu.indexrecord.data.model.toRecord
import com.melonhu.indexrecord.data.repository.assembleAllHistoricalRecords
import com.melonhu.indexrecord.data.repository.assembleRecordHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZhihuQuestionHistoryTest {

    private class TestHistory : RecordSnapshotStorage {
        val rows = linkedMapOf<String, RecordSnapshot>()
        override fun contains(key: String): Boolean = key in rows
        override fun hasIdentity(identity: RecordIdentity): Boolean = rows.values.any {
            it.platform == identity.platform && it.identityId == identity.contentId
        }
        override fun append(snapshot: RecordSnapshot) {
            check(snapshot.key !in rows) { "history must be append-only: ${snapshot.key}" }
            rows[snapshot.key] = snapshot.copy()
        }
    }

    private class TestRepository(val current: MemoryRecordRepository = MemoryRecordRepository()) :
        RecordRepository by current {
        override val history = TestHistory()
        override fun put(record: UniversalRecord) {
            archiveLegacyIndex(record, this, history)
            current.put(record)
        }
    }

    private fun detailQuestion(captureTime: Long = 1000L) = UniversalRecord(
        platform = "zhihu",
        recordType = "question",
        platformId = "zhihu_question_618885757",
        title = "禁止早恋的副作用是什么？",
        content = "问题描述正文",
        authorId = "author_1",
        authorName = "提问者",
        sourceUrl = "https://api.zhihu.com/questions/618885757?include=detail",
        extraMetadata = """{"question_id":"618885757"}""",
        captureTime = captureTime
    )

    private fun feedsAuxiliaryQuestion(captureTime: Long = 2000L) = UniversalRecord(
        platform = "zhihu",
        recordType = "question",
        platformId = "zhihu_question_618885757",
        title = "禁止早恋的副作用是什么？",
        content = "",
        authorId = "",
        authorName = "",
        sourceUrl = "https://api.zhihu.com/questions/618885757/feeds?include=big_card_summary",
        extraMetadata = """{"question_id":"618885757","answer_refs":[{"id":"1917896120379610729"}],"is_auxiliary":true}""",
        captureTime = captureTime
    )

    @Test
    fun auxiliaryFeedsDoesNotSnapshotAndDetailProducesSingleQuestionSnapshot() {
        val repository = TestRepository()
        val persistence = RecordPersistence(repository)
        val detail = detailQuestion()
        val feeds = feedsAuxiliaryQuestion()

        assertFalse(ZhihuQuestionHelpers.isAuxiliaryQuestion(detail))
        assertTrue(ZhihuQuestionHelpers.isAuxiliaryQuestion(feeds))

        persistence.persistCompleted(detail, detail, "raw:10:detail")
        persistence.persistCompleted(feeds, feeds, "raw:11:feeds")

        assertEquals(1, repository.history.rows.size)
        val snapshot = repository.history.rows.values.single().toRecord()
        assertEquals("raw:10:detail", repository.history.rows.keys.single())
        assertEquals("禁止早恋的副作用是什么？", snapshot.title)
        assertEquals("问题描述正文", snapshot.content)

        val index = repository.find("zhihu_question_618885757")
        assertNotNull(index)
        assertEquals("问题描述正文", index!!.content)
        assertTrue(index.extraMetadata.contains("1917896120379610729"))
    }

    @Test
    fun feedsArrivingBeforeDetailDoesNotProduceSpuriousLegacySnapshot() {
        val repository = TestRepository()
        val persistence = RecordPersistence(repository)
        val detail = detailQuestion()
        val feeds = feedsAuxiliaryQuestion()

        persistence.persistCompleted(feeds, feeds, "raw:21:feeds")
        assertEquals(0, repository.history.rows.size)

        persistence.persistCompleted(detail, detail, "raw:20:detail")
        assertEquals(1, repository.history.rows.size)
        assertEquals("raw:20:detail", repository.history.rows.keys.single())
    }

    @Test
    fun assembleRecordHistoryFiltersOutSpuriousAuxiliaryFeedSnapshots() {
        val seed = detailQuestion()
        val feedsAuxiliary = feedsAuxiliaryQuestion()
        val snapshots = listOf(
            recordSnapshot("raw:detail", seed),
            recordSnapshot("raw:feeds", feedsAuxiliary)
        )

        val history = assembleRecordHistory(snapshots, listOf(seed), seed.identity)
        assertEquals(1, history.size)
        assertEquals("raw:detail", history.single().key)

        val allHistory = assembleAllHistoricalRecords(snapshots, listOf(seed))
        assertEquals(1, allHistory.size)
        assertEquals("问题描述正文", allHistory.single().content)
    }
}
