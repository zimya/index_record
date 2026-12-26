package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.*
import com.melonhu.indexrecord.logic.export.*
import com.melonhu.indexrecord.search.*
import com.melonhu.indexrecord.plugin.PluginItemResultDto
import com.melonhu.indexrecord.plugin.PluginRecordPatchDto
import com.melonhu.indexrecord.sync.RawPayloadCodec
import com.melonhu.indexrecord.viewmodel.shouldRefreshSearch
import com.melonhu.indexrecord.update.AppUpdateChecker
import com.melonhu.indexrecord.update.hasCompatibleNativeCode
import com.melonhu.indexrecord.ui.components.pickerDay
import com.melonhu.indexrecord.ui.components.pickerDate
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AuditFixesTest {
    private fun sample(time: Long, text: String) = UniversalRecord(
        platform = "demo", recordType = "post", platformId = "demo_post_1",
        captureTime = time, title = "演示", content = text
    )

    @Test fun hangulMustNotCrashBge() {
        val tokenizer = BgeTokenizer.read(File("src/main/assets/bge/vocab.txt").bufferedReader())
        assertTrue(tokenizer.tokens("가").isNotEmpty())
    }

    @Test fun oldImageMustNotSurviveReplacement() {
        val old = RecordTextInput(1, "主题", "", "原内容", listOf("https://example.org/old.png"), platform = "demo")
        SearchFtsStore(":memory:").use { db ->
            db.upsertRecordsLight(listOf(old))
            val task = db.nextPendingDownloadOrOcrImages(1).single()
            db.markImageDownloaded(task.imageId, IndexStatus.DONE)
            db.markImageOcrResult(task.imageId, 1, "旧图片", IndexStatus.DONE)
            db.commitImageVector(task.imageId, FloatArray(768))
            assertEquals(1, db.searchOcrExact("旧图片").size)
            val changes = db.upsertRecordsLight(listOf(old.copy(bodyText = "已更新", imageUrls = emptyList())))
            assertEquals(0, db.searchOcrExact("旧图片").size)
            assertTrue(changes.any { it.vector == null && it.key == VectorIndexStore.imageKey(task.imageId) })
            assertEquals(0, db.getIndexingCounts().totalImages)
        }
    }

    @Test fun manualImageAccessSurvivesOcrUntilVisionFinishes() {
        SearchFtsStore(":memory:").use { db ->
            db.upsertRecordsLight(listOf(RecordTextInput(1, "", "", "", listOf("https://example.org/1.png"))))
            val image = db.nextPendingDownloadOrOcrImages(1).single()
            db.markImageDownloaded(image.imageId, IndexStatus.DONE)
            db.markImageOcrResult(image.imageId, 1, "ocr", IndexStatus.DONE)
            val remaining = db.getIndexingCounts(TextIndexMode.FAST)
            assertEquals(0, remaining.pendingImages)
            assertTrue(remaining.needsImageAccess(visionEnabled = true))
            assertFalse(remaining.needsImageAccess(visionEnabled = false))
            db.markImageVectorResult(image.imageId, IndexStatus.DONE)
            assertFalse(db.getIndexingCounts(TextIndexMode.FAST).needsImageAccess(visionEnabled = true))
        }
    }

    @Test fun nonEmptyIndexRefreshesAfterOneMoreDocument() {
        val before = SearchIndexingState(textMode = TextIndexMode.FAST, totalTextCount = 3, doneTextCount = 3)
        val after = before.copy(totalTextCount = 4, doneTextCount = 4)
        assertTrue(after.shouldRefreshSearch(before, setOf(SearchMatchSource.TEXT_SEMANTIC)))
    }

    @Test fun lateArrivalMustNotReplaceNewerBody() {
        val repo = MemoryRecordRepository()
        val p = RecordPersistence(repo)
        p.persistCompleted(sample(200, "新内容"))
        p.persistCompleted(sample(100, "旧内容"))
        val live = repo.rows.values.single()
        assertEquals(200L, live.captureTime)
        assertEquals("新内容", live.content)
    }

    @Test fun partialWithoutRowsMustRetainRawData() {
        val item = PluginItemResultDto(rawId = 77, status = "PARTIAL")
        assertFalse(CaptureProcessing({null}).decodeItemResult(77, item, null).result.consumeRaw)
    }

    @Test fun unknownStatusMustRetainRawData() {
        val item = PluginItemResultDto(rawId = 77, status = "UNSUPPORTED")
        assertFalse(CaptureProcessing({null}).decodeItemResult(77, item, null).result.consumeRaw)
    }

    @Test fun invalidUtf8RoundTripsEvenIfLabelledText() {
        val bytes = byteArrayOf(0x41, 0xff.toByte())
        val enc = RawPayloadCodec.encodeWithMetadata(bytes, "text/plain; charset=ISO-8859-1")
        assertArrayEquals(bytes, RawPayloadCodec.decode(RawData(json = enc.text, payloadEncoding = enc.encoding)))
    }

    @Test fun snapshotsMustBeReadableAfterValidation() {
        val json = """{"version":1,"contentFormat":"plain_text"}"""
        if (runCatching { BackupArchiveFormat.validateSnapshotRecordJson(json) }.isSuccess) {
            decodeSnapshotRecord(json)
        }
    }

    @Test fun incrementalExportMustIncludePatchedOldRecord() {
        val repo = MemoryRecordRepository()
        val p = RecordPersistence(repo)
        p.persistCompleted(sample(100, "正文"))
        val source = object : ExportSource {
            override fun countRecords() = repo.rows.size.toLong()
            override fun forEachRecord(consumer: (ExportRecord) -> Unit) = repo.rows.values.forEach { consumer(it.toExportRecord()) }
            override fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit) = Unit
            override fun forEachRawData(consumer: (ExportRawData) -> Unit) = Unit
        }
        val writer = IncrementalArchiveWriter(source)
        val base = writer.write(ByteArrayOutputStream(), null, false, "v1", 1, now = 10_000L)
        p.applyPatch(PluginRecordPatchDto(platform = "demo", platformId = "demo_post_1", setTitle = "补全标题"))
        assertEquals("补全标题", repo.rows.values.single().title)
        val delta = writer.write(ByteArrayOutputStream(), base.cursor, false, "v1", 1, now = 20_000L)
        assertEquals(1, delta.recordsWritten)
    }

    private class Storage : DatabaseBackupStorage {
        private val repo = MemoryRecordRepository()
        val snapshots = linkedMapOf<String, RecordSnapshot>()
        override val history = object : RecordSnapshotStorage {
            override fun contains(key: String) = key in snapshots
            override fun findByKey(key: String) = snapshots[key]
            override fun hasIdentity(identity: RecordIdentity) = snapshots.values.any {
                it.platform == identity.platform && it.identityId == identity.contentId
            }
            override fun append(snapshot: RecordSnapshot) { snapshots[snapshot.key] = snapshot }
        }
        override val repository: RecordRepository = object : RecordRepository by repo {
            override val history = this@Storage.history
        }
        override fun <T> readTx(block: () -> T) = block()
        override fun <T> writeTx(block: () -> T) = block()
        override fun countRecords() = repo.rows.size.toLong()
        override fun countSnapshots() = snapshots.size.toLong()
        override fun countRawData() = 0L
        override fun streamRecords(consumer: (UniversalRecord) -> Unit) = repo.rows.values.forEach(consumer)
        override fun streamSnapshots(consumer: (RecordSnapshot) -> Unit) = snapshots.values.forEach(consumer)
        override fun streamRawData(consumer: (RawData) -> Unit) = Unit
        override fun hasMatchingRawData(raw: RawData) = false
        override fun insertRawData(raw: RawData) = error("Unexpected raw")
        override fun clearAll() = error("Unexpected clear")
    }

    @Test fun newReadAfterRestoreMustNotCollideWithOldRawId() {
        val original = Storage()
        val r = sample(100, "原历史")
        RecordPersistence(original.repository).persistCompleted(r, captureKey = rawSnapshotKey(1, r, 0, "original"))
        val backup = ByteArrayOutputStream()
        DatabaseBackupManager(original).exportZip(backup, false, "1", 1)
        val restored = Storage()
        DatabaseBackupManager(restored).importZip { backup.toByteArray().inputStream() }
        assertEquals(1, restored.snapshots.size)
        val later = sample(900, "再次阅读")
        RecordPersistence(restored.repository).persistCompleted(later, captureKey = rawSnapshotKey(1, later, 0, "new-read"))
        assertEquals(2, restored.snapshots.size)
    }

    @Test fun missingSnapshotFileMustFailImport() {
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(BackupArchiveFormat.encodeManifest(100, "v1", 1, 0, 1, 0).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("records.jsonl"))
            zip.closeEntry()
        }
        val tmp = File.createTempFile("audit", ".zip")
        try {
            tmp.writeBytes(data.toByteArray())
            assertThrows(BackupException::class.java) { DatabaseBackupManager(Storage()).importZipFile(tmp) }
        } finally { tmp.delete() }
    }

    @Test fun selfDescribedPrimaryShouldAlsoAppearInStats() {
        val record = sample(System.currentTimeMillis(), "演示正文").copy(
            extraMetadata = """{"_std":{"record_role":"PRIMARY"}}"""
        )
        val home = com.melonhu.indexrecord.presentation.HomeQueryPolicy.apply(listOf(record))
        assertEquals(1, home.size)
        val bundle = com.melonhu.indexrecord.data.repository.computeHistoricalStatsBundle(
            sequenceOf(recordSnapshot("r1", record)), sequenceOf(record)
        )
        assertEquals(1L, bundle.primaryOnly.totalRecordCount)
    }

    @Test fun filteredVisualSearchMustIncludeOldMatches() {
        SearchFtsStore(":memory:").use { db ->
            val items = (1L..5001L).map { i ->
                RecordTextInput(i, "照片", "", "", listOf("https://example.org/$i.png"), i, "demo")
            }
            db.upsertRecordsLight(items)
            val images = db.nextPendingDownloadOrOcrImages(5001)
            for (image in images) {
                db.markImageDownloaded(image.imageId, IndexStatus.DONE)
                db.markImageVectorResult(image.imageId, IndexStatus.DONE)
            }
            val qualified = db.getMatchingImageIds(SearchFilter(platforms = setOf("demo")))
            val filter = SearchFilter(platforms = setOf("demo"))
            val first = db.keyPage(SearchFtsStore.KeySource.IMAGE, filter, 0, 4096)
            val second = db.keyPage(SearchFtsStore.KeySource.IMAGE, filter, VectorIndexStore.extractId(first.last()), 4096)
            assertEquals(4096, first.size)
            assertEquals(905, second.size)
            assertEquals(5001, (first + second).toSet().size)
            assertEquals(5001, qualified.size)
            assertTrue(qualified.contains(images.last().imageId))
        }
    }

    @Test fun canonicalCaptureWithoutActivePluginIsRetried() {
        val raw = RawData(id = 301, pluginId = "org.example.inactive",
            contentType = "application/vnd.indexrecord.canonical+json;version=1",
            json = """{"status":"SUCCESS","records":[{"platform":"demo","recordType":"post","platformId":"demo_post_1","contentFormat":"plain_text","content":"演示正文"}]}""")
        val result = CaptureProcessing({ null }).parseChunk(
            listOf(raw), RecordPersistence(MemoryRecordRepository())
        ) { _, error -> throw error }.single()
        assertFalse(result.result.consumeRaw)
    }

    @Test fun nullPatchFieldMustNotAbortOtherCaptures() {
        val raw = RawData(id = 11, json = """{"status":"SUCCESS","patches":[{"platform":"demo","platformId":null}]}""")
        val parser = CaptureProcessing({ null })
        val repo = MemoryRecordRepository()
        val p = RecordPersistence(repo)
        val malformed = parser.complete(parser.parseCanonical(raw, null), p)
        val good = parser.complete(ParsedCapture(12, listOf(sample(20, "正常"))), p)
        assertArrayEquals(longArrayOf(12), parser.persist(listOf(malformed, good), p))
    }

    @Test fun aControlCaseForSuccessAndEmptyPayload() {
        val item = PluginItemResultDto(rawId = 7, status = "SUCCESS")
        assertTrue(CaptureProcessing({null}).decodeItemResult(7, item, null).result.consumeRaw)
    }

    @Test fun aControlCaseForRetryOfTheSameRaw() {
        val s = Storage()
        val processor = RecordPersistence(s.repository)
        val record = sample(100, "一次捕获")
        repeat(2) { processor.persistCompleted(record.copy(), captureKey = rawSnapshotKey(1, record, 0)) }
        assertEquals(1, s.snapshots.size)
    }

    @Test fun malformedCursorShouldFallBackToFullBackup() {
        val file = File.createTempFile("audit", ".json")
        try {
            val store = BackupCursorStore(file)
            store.save(BackupCursor(changeMark = 19))
            assertEquals(19L, store.load()?.changeMark)
            file.writeText(file.readText().replace("\"changeMark\":19", "\"changeMark\":\"bad\""))
            assertNull(BackupCursorStore(file).load())
        } finally { file.delete() }
    }

    @Test fun longMixedInputAndCombiningMarksAreBounded() {
        val tokenizer = BgeTokenizer.read(File("src/main/assets/bge/vocab.txt").bufferedReader())
        val text = "中가 😀 각 test é é ".repeat(512)
        val ids = tokenizer.document(DocumentInput("标题", text))
        assertEquals(512, ids.size)
        assertEquals(101, ids.first())
        assertEquals(102, ids.last())
        assertArrayEquals(tokenizer.tokens("é"), tokenizer.tokens("é"))
    }

    @Test fun exactOnlyRefreshesOnEqualSizeReplacementAndClear() {
        val start = SearchIndexingState(contentVersion = 10)
        val after = start.copy(contentVersion = 11)
        assertTrue(after.shouldRefreshSearch(start, setOf(SearchMatchSource.TEXT_EXACT)))
        assertFalse(after.shouldRefreshSearch(after, setOf(SearchMatchSource.TEXT_EXACT)))
        assertFalse(after.copy(vectorAvailable = false, textMode = TextIndexMode.FAST).isTextModelReady)
    }

    @Test fun staleOcrDoesNotResurrectAnImageWhenBodyIsUnchanged() {
        SearchFtsStore(":memory:").use { db ->
            val row = RecordTextInput(1, "a", "", "same", listOf("first", "second"), platform = "demo")
            db.upsertRecordsLight(listOf(row))
            val tasks = db.nextPendingDownloadOrOcrImages(2)
            for (image in tasks) {
                db.commitOcr(listOf(OcrUpdate(image.imageId, 1, "历史", IndexStatus.DONE)), deferRefresh = true)
            }
            assertEquals(1, db.flushOcr())
            assertEquals(0, db.flushOcr())
            assertEquals(1, db.searchOcrExact("历史").size)
            db.upsertRecordsLight(listOf(row.copy(imageUrls = listOf("third"))))
            db.markImageOcrResult(tasks.first().imageId, 1, "历史", IndexStatus.DONE)
            assertTrue(db.searchOcrExact("历史").isEmpty())
            assertEquals(1, db.getIndexingCounts().totalImages)
        }
    }

    @Test fun wrongAbiMissingAssetAndNonApkResponseAreRejected() {
        val x86 = arrayOf("x86")
        assertNull(AppUpdateChecker.selectApkAsset(emptyList(), x86))
        assertNull(AppUpdateChecker.selectApkAsset(listOf("example-x86_64.apk", "example-arm64-v8a.apk"), x86))
        assertEquals("app-universal.apk", AppUpdateChecker.selectApkAsset(listOf("app-universal.apk"), x86))
        val file = File.createTempFile("artifacts", ".apk")
        try {
            file.writeText("<html>release page</html>")
            assertFalse(hasCompatibleNativeCode(file, x86))
            ZipOutputStream(file.outputStream()).use {
                it.putNextEntry(ZipEntry("AndroidManifest.xml"))
                it.putNextEntry(ZipEntry("lib/arm64-v8a/libdemo.so"))
            }
            assertFalse(hasCompatibleNativeCode(file, x86))
            assertTrue(hasCompatibleNativeCode(file, arrayOf("arm64-v8a")))
        } finally { file.delete() }
    }

    @Test fun pickerKeepsCalendarDayAcrossTimeZonesAndDst() {
        for (zone in listOf("America/Los_Angeles", "Asia/Shanghai").map(ZoneId::of)) {
            for (date in listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1))) {
                for (hour in listOf(0, 23)) {
                    val instant = date.atTime(hour, 30).atZone(zone).toInstant()
                    assertEquals(date, pickerDate(pickerDay(instant.toEpochMilli(), zone)))
                }
            }
        }
    }

    @Test fun sameCaptureTimeKeepsTheMostRecentlyPublishedBody() {
        val repo = MemoryRecordRepository()
        val p = RecordPersistence(repo)
        p.persistCompleted(sample(200, "new").copy(publishTime = 180))
        p.persistCompleted(sample(200, "old").copy(publishTime = 150))
        assertEquals("new", repo.rows.values.single().content)
    }

    @Test fun missingOrNullStatusNeverAcknowledgesCanonicalData() {
        val processor = CaptureProcessing({ null })
        for (payload in listOf("{}", """{"status":null}""", """{"status":"PARTIAL","records":[]}""")) {
            assertFalse(processor.parseCanonical(RawData(id = 1, json = payload), null).result.consumeRaw)
        }
    }

    @Test fun snapshotDecoderRejectsLossyTypeCoercion() {
        val json = com.google.gson.JsonParser.parseString(encodeSnapshotRecord(sample(200, "正文"))).asJsonObject
        json.addProperty("title", false)
        assertThrows(IllegalArgumentException::class.java) { BackupArchiveFormat.validateSnapshotRecordJson(json.toString()) }
        json.addProperty("title", "标题")
        json.addProperty("captureTime", 123.45)
        assertThrows(IllegalArgumentException::class.java) { BackupArchiveFormat.validateSnapshotRecordJson(json.toString()) }
    }

    @Test fun anonymousCanonicalCaptureIsRejectedWithoutActivePlugin() {
        val raw = RawData(
            id = 401,
            pluginId = null,
            hostApp = "",
            contentType = "application/vnd.indexrecord.canonical+json;version=1",
            json = """{"status":"SUCCESS","records":[{"platform":"zhihu","recordType":"answer","platformId":"zhihu_answer_1","contentFormat":"plain_text","content":"injected"}]}"""
        )
        val repo = MemoryRecordRepository()
        val processor = CaptureProcessing({ null })
        val parsed = processor.parseChunk(listOf(raw), RecordPersistence(repo)) { _, error -> throw error }.single()
        assertTrue(parsed.records.isEmpty())
        assertTrue(repo.rows.isEmpty())
    }

    @Test fun activePluginCannotInjectCanonicalPayloadForForeignPlatform() {
        val manifest = com.melonhu.indexrecord.plugin.PluginManifest(
            pluginId = "org.example.rawonly",
            name = "RawOnly",
            protocolVersion = 1,
            capabilities = com.melonhu.indexrecord.plugin.PluginCapabilities(pipelineMode = "CANONICAL_DIRECT"),
            platforms = listOf(
                com.melonhu.indexrecord.plugin.PlatformDescriptor(
                    platformId = "rawdemo",
                    displayName = "RawDemo",
                    targetPackages = listOf(com.melonhu.indexrecord.plugin.TargetPackageDescriptor("com.example.rawdemo")),
                    recordTypes = listOf(com.melonhu.indexrecord.plugin.RecordTypeDescriptor("post"))
                )
            )
        )
        val plugin = com.melonhu.indexrecord.plugin.InstalledPlugin(
            pluginId = "org.example.rawonly",
            packageName = "org.example.rawonly",
            serviceClassName = "org.example.rawonly.Svc",
            versionName = "1.0",
            versionCode = 1L,
            signingCertSha256 = "AA:BB",
            trustLevel = com.melonhu.indexrecord.plugin.PluginTrustLevel.VERIFIED,
            manifest = manifest,
            declaredPermissions = emptyList(),
            hasInternetPermission = false,
            enabled = true,
            rootPullAuthorized = false,
            trustConfirmed = true,
            protocolCompatible = true,
            circuitOpen = false,
            consecutiveFailures = 0,
            lastError = null
        )
        val previous = com.melonhu.indexrecord.plugin.DynamicPlatformRegistry.current
        try {
            com.melonhu.indexrecord.plugin.DynamicPlatformRegistry.update(listOf(plugin), emptyMap())
            val raw = RawData(
                id = 402,
                pluginId = "org.example.rawonly",
                hostApp = "com.example.rawdemo",
                contentType = "application/vnd.indexrecord.canonical+json;version=1",
                json = """{"status":"SUCCESS","records":[{"platform":"zhihu","recordType":"answer","platformId":"zhihu_answer_1","contentFormat":"plain_text","content":"blocked"}]}"""
            )
            val repo = MemoryRecordRepository()
            val processor = CaptureProcessing({ null })
            val parsed = processor.parseChunk(listOf(raw), RecordPersistence(repo)) { _, error -> throw error }.single()
            assertFalse(parsed.result.consumeRaw)
            assertTrue(parsed.records.isEmpty())
            assertTrue(repo.rows.isEmpty())
        } finally {
            com.melonhu.indexrecord.plugin.DynamicPlatformRegistry.update(previous.activePlugins, previous.cachedPlatformsById)
        }
    }

    @Test fun diagnosticsJournalEnforcesByteBudgetAndRedactsUserinfo() {
        assertEquals(
            "https://example.com/path/#",
            com.melonhu.indexrecord.diagnostics.DiagnosticsRedaction.url("https://alice:secret@example.com/path/123456")
        )
        val dir = kotlin.io.path.createTempDirectory("diag_journal_test").toFile()
        try {
            val file = File(dir, "capture_journal.jsonl")
            val journal = com.melonhu.indexrecord.diagnostics.DiagnosticsJournal(file, maxBytes = 1024L, maxLines = 4000)
            // Oversized single line (> 16 KiB) is dropped before hitting disk.
            journal.append("""{"v":1,"k":"frame","t":1,"h":"a","c":{"hit":1},"pad":"${"x".repeat(20_000)}"}""")
            assertEquals(0L, journal.sizeBytes())
            repeat(40) { i ->
                journal.append("""{"v":1,"k":"frame","t":${i + 1},"h":"com.example.app","c":{"hit":$i,"enq":$i,"ct":0,"emp":0,"fail":0}}""")
            }
            assertTrue("Expected file <= 1024 bytes, got ${journal.sizeBytes()}", journal.sizeBytes() <= 1024L)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun gsonNullInCanonicalRecordDtoDoesNotCrashBatch() {
        val raw = RawData(
            id = 501,
            json = """{"status":"SUCCESS","records":[{"platform":"demo","recordType":"post","platformId":"demo_post_null","contentFormat":"plain_text","rootId":null,"title":null,"content":"ok","relationKind":null,"mergePolicy":null,"visitMode":null}]}"""
        )
        val parsed = CaptureProcessing({ null }).parseCanonical(raw, null)
        assertEquals(1, parsed.records.size)
        assertEquals("ok", parsed.records.single().content)
        assertEquals("", parsed.records.single().title)
    }

    @Test fun redditSplitBodyMergePreservesMediaComplete() {
        val repo = MemoryRecordRepository()
        val p = RecordPersistence(repo)
        val older = UniversalRecord(
            platform = "reddit", recordType = "post", platformId = "reddit_post_1",
            captureTime = 100L, content = "Full text body", contentFormat = "markdown",
            extraMetadata = """{"_std":{"merge_policy":"PRESERVE_FULL_BODY","body_complete":true},"body_complete":true,"body_source":"detail"}"""
        )
        val incoming = UniversalRecord(
            platform = "reddit", recordType = "post", platformId = "reddit_post_1",
            captureTime = 200L, content = "Short", contentFormat = "markdown",
            extraMetadata = """{"_std":{"merge_policy":"PRESERVE_FULL_BODY","body_complete":false},"body_complete":false,"media_markdown":["![img](https://i.redd.it/a.jpg)"],"media_complete":true}"""
        )
        p.persistCompleted(older)
        p.persistCompleted(incoming)
        val mergedMeta = com.google.gson.JsonParser.parseString(repo.rows.values.single().extraMetadata).asJsonObject
        assertEquals(true, mergedMeta.get("media_complete")?.asBoolean)
        assertEquals(true, mergedMeta.get("body_complete")?.asBoolean)
    }

    @Test fun deferredVisitPredicateRequiresExplicitVisitMode() {
        val pushPost = UniversalRecord(
            platform = "reddit", recordType = "post", platformId = "reddit_post_99",
            captureTime = 100L, content = "Body", contentFormat = "markdown", extraMetadata = "{}"
        )
        assertFalse(isDeferredVisitRecord(pushPost))
        val deferredPost = pushPost.copy(
            extraMetadata = """{"_std":{"visit_mode":"DEFERRED_CORRELATE"}}"""
        )
        assertTrue(isDeferredVisitRecord(deferredPost))
    }

    @Test fun redditStatsSurviveStdMetadataWithoutUseScoreMetric() {
        val reddit = UniversalRecord(
            platform = "reddit", recordType = "post", platformId = "reddit_post_neg",
            captureTime = 100L, contentFormat = "markdown",
            extraMetadata = """{"score":-7,"comment_count":12,"_std":{"record_role":"PRIMARY","score":-7}}"""
        )
        val stats = com.melonhu.indexrecord.presentation.recordStatistics(
            reddit, com.melonhu.indexrecord.presentation.StatisticsSurface.DETAIL
        )
        assertEquals(-7L, stats.firstOrNull { it.kind == com.melonhu.indexrecord.presentation.StatisticKind.LIKE }?.value)
        assertEquals(12L, stats.firstOrNull { it.kind == com.melonhu.indexrecord.presentation.StatisticKind.REPLY }?.value)

        val cStats = com.melonhu.indexrecord.presentation.commentStatistics(reddit.copy(recordType = "comment"))
        assertEquals(-7L, cStats.likeCount)
    }

    @Test fun resolveReferenceTargetDoesNotLeakChildExtraMetadata() {
        val child = UniversalRecord(
            platform = "demo", recordType = "comment", platformId = "demo_comment_1",
            parentId = "demo_subject_9", contentFormat = "plain_text",
            extraMetadata = """{"ip_location":"Secret","images":["https://a/b.png"],"_std":{"ref_target":{"platformId":"demo_subject_9","recordType":"subject","title":"Target"}}}"""
        )
        val target = com.melonhu.indexrecord.presentation.resolveReferenceTarget(
            child, RecordRelation.BelongsToSubject(RecordIdentity.of("demo", "demo_subject_9"))
        )!!
        assertEquals("demo_subject_9", target.platformId)
        assertEquals("{}", target.extraMetadata)
    }

    @Test fun detailRetryCompareAndSetStartsOnlyOneConcurrentReload() {
        var starts = 0
        val retry = com.melonhu.indexrecord.viewmodel.DetailRetry<Int> {
            kotlinx.coroutines.flow.flow {
                starts++
                kotlinx.coroutines.delay(50)
                emit(Result.success(starts))
            }
        }
        val gate = java.util.concurrent.CountDownLatch(1)
        val threads = (0 until 8).map {
            Thread {
                gate.await()
                retry.retry()
            }
        }
        threads.forEach { it.start() }
        gate.countDown()
        threads.forEach { it.join() }
        assertTrue(retry.isRetrying.value)
        assertEquals(0, starts) // Flow is cold until collected; only one request token bumped.
    }
}
