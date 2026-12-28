package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.*
import com.melonhu.indexrecord.data.repository.*
import com.melonhu.indexrecord.logic.export.IncrementalArchiveWriter
import com.melonhu.indexrecord.plugin.PluginRecordPatchDto
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import io.objectbox.BoxStore
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class StorageIntegrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun database(): BoxStore = MyObjectBox.builder().directory(tmp.newFolder()).build()

    private fun sample(id: Int = 1) = UniversalRecord(
        platform = "demo", recordType = "post", platformId = "demo_post_$id",
        captureTime = 100, title = "before", content = "正文",
        extraMetadata = """{"_std":{"record_role":"PRIMARY"}}"""
    )

    @Test fun clearGenerationIsAtomicAndSurvivesAReopenWithMoreNewChanges() {
        val dir = tmp.newFolder()
        MyObjectBox.builder().directory(dir).build().use { store ->
            val db = ObjectBoxBackupStorage(store)
            db.writeTx { db.putRecords(listOf(sample())) }
            assertThrows(IllegalStateException::class.java) {
                db.writeTx { db.clearAll(); error("rollback") }
            }
            assertEquals(0L, store.recordStoreGeneration())
            assertEquals(1L, db.readTx { db.countRecords() })
            db.writeTx { db.clearAll() }
            assertEquals(1L, store.recordStoreGeneration())
        }
        MyObjectBox.builder().directory(dir).build().use { store ->
            val db = ObjectBoxBackupStorage(store)
            db.writeTx { db.putRecords((3..5).map(::sample)) }
            assertEquals(1L, store.recordStoreGeneration())
            assertEquals(3L, db.readTx { db.repository.find("demo_post_5")!!.changeId })
            db.writeTx { db.clearAll() }
            assertEquals(2L, store.recordStoreGeneration())
        }
    }

    @Test fun patchDeltaRestoresOnlyChangedRowWithoutAddingARead() {
        database().use { source ->
            val db = ObjectBoxBackupStorage(source)
            val persistence = RecordPersistence(db.repository)
            db.writeTx { persistence.persistCompleted(sample(), captureKey = "raw2:first") }
            val writer = IncrementalArchiveWriter(ObjectBoxExportSource(source))
            val full = ByteArrayOutputStream()
            val base = writer.write(full, null, false, "1", 1)
            db.writeTx {
                persistence.applyPatch(PluginRecordPatchDto(platform = "demo", platformId = "demo_post_1", setTitle = "after"))
            }
            val delta = ByteArrayOutputStream()
            val diff = writer.write(delta, base.cursor, false, "1", 1)
            assertEquals(1, diff.recordsWritten)
            assertEquals(0, diff.snapshotsWritten)
            assertEquals(0, writer.write(ByteArrayOutputStream(), diff.cursor, false, "1", 1).recordsWritten)
            database().use { target ->
                val storage = ObjectBoxBackupStorage(target)
                val manager = DatabaseBackupManager(storage)
                manager.importZip { full.toByteArray().inputStream() }
                repeat(2) { manager.importZip { delta.toByteArray().inputStream() } }
                val current = storage.repository.find("demo_post_1")!!
                assertEquals("after", current.title)
                assertEquals(100L, current.captureTime)
                assertEquals(1L, storage.countSnapshots())
                repeat(2) {
                    storage.writeTx {
                        RecordPersistence(storage.repository).persistCompleted(sample(),
                            captureKey = rawSnapshotKey(1, sample(), 0, "second"))
                    }
                }
                assertEquals(2L, storage.countSnapshots())
            }
        }
    }

    @Test fun rollbackAndRetryDoNotPublishOrResurrectFailedRows() {
        database().use { store ->
            val db = ObjectBoxBackupStorage(store)
            val p = RecordPersistence(db.repository)
            assertThrows(IllegalStateException::class.java) {
                db.writeTx {
                    p.persistCompleted(sample())
                    error("rollback")
                }
            }
            assertEquals(0L, db.readTx { db.countSnapshots() })
            db.writeTx { p.persistCompleted(sample(2)) }
            db.readTx {
                assertNull(db.repository.find("demo_post_1"))
                assertEquals(1L, db.repository.find("demo_post_2")!!.changeId)
                assertEquals(1L, db.countSnapshots())
            }
        }
    }

    @Test fun orderedPagingAcrossBatchesAndSingleChangeAtScale() {
        database().use { store ->
            val db = ObjectBoxBackupStorage(store)
            db.writeTx { db.putRecords((1..10000).map(::sample)) }
            val rows = HomeRecordRepository(store).readPage(HomeQueryFilter(types = setOf("demo:post")), 270)
            assertTrue(rows.more)
            assertEquals((10000L downTo 9731L).toList(), rows.records.map { it.id })
            val export = ObjectBoxExportSource(store)
            val writer = IncrementalArchiveWriter(export)
            val full = writer.write(ByteArrayOutputStream(), null, false, "1", 1)
            db.writeTx {
                RecordPersistence(db.repository).applyPatch(PluginRecordPatchDto(
                    platform = "demo", platformId = "demo_post_8", setTitle = "after"))
            }
            val delta = writer.write(ByteArrayOutputStream(), full.cursor, false, "1", 1)
            assertEquals(1, delta.recordsWritten)
            assertEquals(10001L, delta.cursor.changeMark)
        }
    }

    @Test fun incrementalStatsAgreeWithFreshRead() {
        database().use { store ->
            val db = ObjectBoxBackupStorage(store)
            val p = RecordPersistence(db.repository)
            val history = RecordHistoryRepository(store)
            db.writeTx { p.persistCompleted(sample()) }
            runBlocking {
                withTimeout(10000) {
                    val counts = history.observeStatsResult().map { it.getOrThrow().primaryOnly.totalRecordCount }
                        .distinctUntilChanged().onEach {
                            if (it == 1L) db.writeTx { p.persistCompleted(sample()) }
                        }.take(2).toList()
                    assertEquals(listOf(1L, 2L), counts)
                    assertEquals(2L, history.observeStatsResult().first().getOrThrow().primaryOnly.totalRecordCount)
                }
            }
        }
    }

    @Test fun mixedRedditRootsAndCanonicalRolesResolveLatest() {
        database().use { store ->
            val db = ObjectBoxBackupStorage(store)
            val parent = sample().copy(platform = "reddit", recordType = "comment", platformId = "reddit_comment_a", rootId = "post")
            val child = parent.copy(platformId = "reddit_comment_b", rootId = null, parentId = parent.platformId)
            val leaf = parent.copy(platformId = "reddit_comment_c", parentId = child.platformId)
            val seed = sample().copy(canonicalId = "demo_post_1")
            val newer = seed.copy(platformId = "other_role", title = "latest", captureTime = 200)
            db.writeTx { db.putRecords(listOf(parent, child, leaf, seed, newer)) }
            val graph = RecordGraphRepository(store)
            runBlocking {
                val detail = graph.observeStandardDetail(parent).first().getOrThrow()
                assertEquals(setOf(child.platformId, leaf.platformId), detail.comments.map { it.platformId }.toSet())
                assertEquals("latest", graph.observeStandardDetail(seed).first().getOrThrow().record.title)
            }
        }
    }

    @Test fun confirmedCleanupAndRepeatedImportRespectRawEventIds() {
        database().use { source ->
            val box = source.boxFor(RawData::class.java)
            val raw = RawData(json = "payload", url = "path", eventId = "old")
            val throughId = box.put(raw)
            box.put(raw.copy(id = 0, eventId = "new1"))
            box.put(raw.copy(id = 0, eventId = "new2"))
            assertEquals(1L, clearConfirmedRaw(source, throughId))
            val bytes = ByteArrayOutputStream()
            DatabaseBackupManager(ObjectBoxBackupStorage(source)).exportZip(bytes, true, "1", 1)
            database().use { target ->
                val manager = DatabaseBackupManager(ObjectBoxBackupStorage(target))
                repeat(2) { manager.importZip { bytes.toByteArray().inputStream() } }
                val events = target.boxFor(RawData::class.java).all.map { it.eventId }
                assertEquals(listOf("new1", "new2"), events)
            }
        }
    }

    @Test fun countMismatchRollsBackImportedRecordsAndSuppressesNotification() {
        val bytes = ByteArrayOutputStream()
        val format = com.melonhu.indexrecord.logic.export.BackupArchiveFormat
        java.util.zip.ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry(format.ENTRY_MANIFEST))
            zip.write(format.encodeManifest(100, "v1", 1, 2, 0, 0).toByteArray())
            zip.putNextEntry(java.util.zip.ZipEntry(format.ENTRY_RECORDS))
            zip.write(encodeSnapshotRecord(sample()).toByteArray())
        }
        var commits = 0
        val observer = object : RecordStorageObserver {
            override fun onImportCommitted() { commits++ }
        }
        RecordStorageEvents.registerObserver(observer)
        try {
            database().use { store ->
                val db = ObjectBoxBackupStorage(store)
                val manager = DatabaseBackupManager(db)
                assertThrows(BackupException::class.java) { manager.importZip { bytes.toByteArray().inputStream() } }
                assertEquals(0L, manager.overview().recordCount)
                assertEquals(0, commits)
                db.writeTx { db.putRecords(listOf(sample(2))) }
                assertEquals(1, commits)
                assertEquals(1L, manager.overview().recordCount)
            }
        } finally { RecordStorageEvents.unregisterObserver(observer) }
    }

    @Test fun upgradeBackfillsBothMissingAndExplicitZeroChangeIdsOnly() {
        database().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val old = store.callInTx(java.util.concurrent.Callable { io.objectbox.LegacyRecordFixture.insert(box) })
            val zero = box.put(sample())
            box.put(sample(2).copy(changeId = 1))
            fun ids(before: Long) = box.query(com.melonhu.indexrecord.search.legacyIndexRows(before))
                .orderDesc(UniversalRecord_.id).build().use { it.findIds().toList() }
            assertEquals(listOf(zero, old), ids(Long.MAX_VALUE))
            assertEquals(listOf(old), ids(zero))
            assertTrue(ids(old).isEmpty())
        }
    }

    @Test fun crossChunkTwitterImportDoesNotFabricateLegacySnapshot() {
        val bytes = ByteArrayOutputStream()
        database().use { source ->
            val box = source.boxFor(UniversalRecord::class.java)
            // Place twitter_tweet_X in chunk 1 (index 0) and twitter_comment_X in chunk 2 (index 505).
            val tweet = UniversalRecord(
                platform = "twitter", recordType = "tweet", platformId = "twitter_tweet_900",
                captureTime = 1000L, publishTime = 1000L, content = "Tweet body", contentFormat = "plain_text"
            )
            box.put(tweet)
            for (i in 1..505) {
                box.put(sample(i).copy(platformId = "demo_post_pad_$i"))
            }
            val commentRole = UniversalRecord(
                platform = "twitter", recordType = "comment", platformId = "twitter_comment_900",
                captureTime = 2000L, publishTime = 1000L, content = "Tweet body updated", parentId = "twitter_tweet_1",
                contentFormat = "plain_text"
            )
            box.put(commentRole)
            val snapBox = source.boxFor(RecordSnapshot::class.java)
            snapBox.put(recordSnapshot("raw:1:twitter_tweet_900", tweet))
            DatabaseBackupManager(ObjectBoxBackupStorage(source)).exportZip(bytes, true, "1", 1)
        }
        database().use { target ->
            DatabaseBackupManager(ObjectBoxBackupStorage(target)).importZip { bytes.toByteArray().inputStream() }
            val snaps = target.boxFor(RecordSnapshot::class.java).all.filter { it.platform == "twitter" }
            assertTrue("Unexpected legacy snapshot fabricated: $snaps", snaps.none { it.legacy })
            assertEquals(1, snaps.size)
        }
    }

    @Test fun sameChunkUnboundZhihuAnswerBindsToSubsequentQuestion() {
        val bytes = ByteArrayOutputStream()
        database().use { source ->
            val box = source.boxFor(UniversalRecord::class.java)
            box.put(
                UniversalRecord(
                    platform = "zhihu", recordType = "answer", platformId = "zhihu_answer_77",
                    captureTime = 1000L, content = "Answer body", contentFormat = "plain_text",
                    extraMetadata = """{"question_id":"55"}"""
                )
            )
            box.put(
                UniversalRecord(
                    platform = "zhihu", recordType = "question", platformId = "zhihu_question_55",
                    captureTime = 1100L, title = "Q?", contentFormat = "plain_text",
                    extraMetadata = """{"question_id":"55","answer_refs":[]}"""
                )
            )
            DatabaseBackupManager(ObjectBoxBackupStorage(source)).exportZip(bytes, true, "1", 1)
        }
        database().use { target ->
            DatabaseBackupManager(ObjectBoxBackupStorage(target)).importZip { bytes.toByteArray().inputStream() }
            val answer = target.boxFor(UniversalRecord::class.java).all.first { it.platformId == "zhihu_answer_77" }
            assertEquals("zhihu_question_55", answer.parentId)
        }
    }

    @Test fun homeKeysetPaginationMatchesFullOrderWithSharedTimestamps() {
        database().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val batch = (1..1000).map { i ->
                UniversalRecord(
                    platform = "demo", recordType = "post", platformId = "demo_post_k_$i",
                    captureTime = 1_000_000L + (i / 3) * 10L,
                    content = "item $i", contentFormat = "plain_text",
                    extraMetadata = """{"_std":{"record_role":"PRIMARY"}}"""
                )
            }
            box.put(batch)
            val repo = com.melonhu.indexrecord.data.repository.HomeRecordRepository(store)
            val page = repo.readPage(com.melonhu.indexrecord.presentation.HomeQueryFilter(), 600)
            assertTrue(page.more)
            assertEquals(600, page.records.size)
            val expected = box.all.sortedWith(compareByDescending<UniversalRecord> { it.captureTime }.thenByDescending { it.id })
                .take(600).map { it.id }
            assertEquals(expected, page.records.map { it.id })
        }
    }
}
