package com.melonhu.indexrecord

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.ForumRecordMetadata
import com.melonhu.indexrecord.data.model.PendingRecordSnapshot
import com.melonhu.indexrecord.data.model.QaCollectionMetadata
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.decodeSnapshotRecord
import com.melonhu.indexrecord.data.model.decodeSnapshotStatsEntry
import com.melonhu.indexrecord.data.model.encodeSnapshotRecord
import com.melonhu.indexrecord.data.model.isAuxiliaryNoSnapshot
import com.melonhu.indexrecord.data.model.toSnapshot
import com.melonhu.indexrecord.logic.CaptureProcessing
import com.melonhu.indexrecord.logic.DeferredReadVisit
import com.melonhu.indexrecord.logic.ParsedCapture
import com.melonhu.indexrecord.logic.PluginRecordConverter
import com.melonhu.indexrecord.logic.RecordPersistence
import com.melonhu.indexrecord.logic.RecordRepository
import com.melonhu.indexrecord.logic.RecordSnapshotStorage
import com.melonhu.indexrecord.logic.export.BackupArchiveFormat
import com.melonhu.indexrecord.logic.toExportRawData
import com.melonhu.indexrecord.logic.toExportRecord
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PlatformDescriptor
import com.melonhu.indexrecord.plugin.PluginCapabilities
import com.melonhu.indexrecord.plugin.PluginHealthState
import com.melonhu.indexrecord.plugin.PluginItemResultDto
import com.melonhu.indexrecord.plugin.PluginManifest
import com.melonhu.indexrecord.plugin.PluginManifestCodec
import com.melonhu.indexrecord.plugin.PluginReadVisitDto
import com.melonhu.indexrecord.plugin.PluginRecordDto
import com.melonhu.indexrecord.plugin.PluginRecordPatchDto
import com.melonhu.indexrecord.plugin.PluginRuntimeStatus
import com.melonhu.indexrecord.plugin.PluginTrustLevel
import com.melonhu.indexrecord.plugin.QaAnswerRefDto
import com.melonhu.indexrecord.plugin.QaCollectionMetaDto
import com.melonhu.indexrecord.plugin.RecordRole
import com.melonhu.indexrecord.plugin.RecordTypeDescriptor
import com.melonhu.indexrecord.plugin.StandardMetadataDto
import com.melonhu.indexrecord.plugin.TargetPackageDescriptor
import com.melonhu.indexrecord.presentation.HomeRecordGroupPresentation
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.SourceLinkMode
import com.melonhu.indexrecord.presentation.historyMetadataChanges
import com.melonhu.indexrecord.presentation.replySectionPresentation
import com.melonhu.indexrecord.presentation.resolveRecordSourceLink
import com.melonhu.indexrecord.search.ImageSearchProcessor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditRegressionTest {

    @After
    fun tearDown() {
        DynamicPlatformRegistry.update(emptyList(), emptyMap())
    }

    @Test
    fun zhihuFullQuestionAndFeedsAuxiliaryNeverPoisonInEitherOrder() {
        val repo = InMemoryRepo()
        val persistence = RecordPersistence(repo)

        val fullQuestion = convertOk(
            PluginRecordDto(
                platform = "zhihu",
                recordType = "question",
                platformId = "zhihu_question_77",
                title = "完整问题标题",
                content = "<p>详细问题描述</p>",
                contentFormat = "html",
                authorId = "u1",
                authorName = "Alice",
                sourceUrl = "https://www.zhihu.com/question/77",
                mergePolicy = "MERGE_EXTRA_NON_EMPTY",
                extraMetadataJson = """{"question_id":"77","answer_refs":[{"id":"a1","excerpt":"ans1"}]}""",
                stdMetadata = StandardMetadataDto(
                    qa = QaCollectionMetaDto(
                        excerpt = "问题摘要",
                        answerRefs = listOf(QaAnswerRefDto(id = "a1", targetPlatformId = "zhihu_answer_a1"))
                    )
                )
            )
        )
        val feedsAux = convertOk(
            PluginRecordDto(
                platform = "zhihu",
                recordType = "question",
                platformId = "zhihu_question_77",
                title = "完整问题标题",
                content = "",
                sourceUrl = "https://api.zhihu.com/questions/77/feeds",
                mergePolicy = "NO_SNAPSHOT_AUXILIARY",
                extraMetadataJson = """{"question_id":"77","is_auxiliary":true,"is_feed_response":true,"answer_refs":[{"id":"a2","excerpt":"ans2"}]}""",
                stdMetadata = StandardMetadataDto(
                    qa = QaCollectionMetaDto(
                        answerRefs = listOf(QaAnswerRefDto(id = "a2", targetPlatformId = "zhihu_answer_a2"))
                    )
                )
            )
        )

        // Order A: Full question first, then /feeds auxiliary
        persistence.persistCompleted(fullQuestion.copy(), captureKey = "cap:full")
        persistence.persistCompleted(feedsAux.copy(), captureKey = "cap:aux")

        val mergedA = repo.find("zhihu_question_77")!!
        assertFalse("Full question must NOT be poisoned as auxiliary", isAuxiliaryNoSnapshot(mergedA))
        assertEquals("https://www.zhihu.com/question/77", mergedA.sourceUrl)
        assertEquals("<p>详细问题描述</p>", mergedA.content)
        val extraA = JsonParser.parseString(mergedA.extraMetadata).asJsonObject
        assertFalse(extraA.has("is_auxiliary"))
        assertFalse(extraA.has("is_feed_response"))
        assertEquals(setOf("a1", "a2"), QaCollectionMetadata.from(mergedA).answerRefs.map { it.id }.toSet())
        assertEquals(2, extraA.getAsJsonArray("answer_refs").size())
        assertEquals(1, repo.history.snapshots.size)

        // Order B: /feeds auxiliary first, then full question upgrades it
        val repoB = InMemoryRepo()
        val persistenceB = RecordPersistence(repoB)
        persistenceB.persistCompleted(feedsAux.copy(), captureKey = "cap:aux2")
        assertEquals(0, repoB.history.snapshots.size)
        persistenceB.persistCompleted(fullQuestion.copy(), captureKey = "cap:full2")

        val mergedB = repoB.find("zhihu_question_77")!!
        assertFalse("Upgraded full question must NOT remain auxiliary", isAuxiliaryNoSnapshot(mergedB))
        val extraB = JsonParser.parseString(mergedB.extraMetadata).asJsonObject
        assertFalse(extraB.has("is_auxiliary"))
        assertFalse(extraB.has("is_feed_response"))
        assertEquals(setOf("a1", "a2"), QaCollectionMetadata.from(mergedB).answerRefs.map { it.id }.toSet())
        assertEquals(1, repoB.history.snapshots.size)
    }

    @Test
    fun preserveFullBodyDoesNotDowngradeCompletenessFlagsOrZeroCounters() {
        val repo = InMemoryRepo()
        val persistence = RecordPersistence(repo)

        val fullWeibo = convertOk(
            PluginRecordDto(
                platform = "weibo",
                recordType = "status",
                platformId = "weibo_status_1",
                content = "这是完整长微博正文内容，非常详细。",
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = true,
                extraMetadataJson = """{"full_text":true,"like_count":88}""",
                stdMetadata = StandardMetadataDto(likeCount = 88L)
            )
        )
        val previewWeibo = convertOk(
            PluginRecordDto(
                platform = "weibo",
                recordType = "status",
                platformId = "weibo_status_1",
                content = "截断预览...",
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = false,
                extraMetadataJson = """{"full_text":false,"like_count":0}""",
                stdMetadata = StandardMetadataDto(likeCount = 0L)
            )
        )
        val longerPreview = convertOk(
            PluginRecordDto(
                platform = "weibo",
                recordType = "status",
                platformId = "weibo_status_1",
                content = "这是一条字符数更长但依然是未展开的预览文案，不应覆盖全文内容！！",
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = false,
                extraMetadataJson = """{"full_text":false,"like_count":0}""",
                stdMetadata = StandardMetadataDto(likeCount = 0L)
            )
        )

        persistence.persistCompleted(fullWeibo, captureKey = "cap:1")
        persistence.persistCompleted(previewWeibo, captureKey = "cap:2")
        persistence.persistCompleted(longerPreview, captureKey = "cap:3")

        val finalRec = repo.find("weibo_status_1")!!
        assertEquals("这是完整长微博正文内容，非常详细。", finalRec.content)
        val meta = JsonParser.parseString(finalRec.extraMetadata).asJsonObject
        assertTrue(meta.get("full_text").asBoolean)
        assertTrue(meta.getAsJsonObject("_std").get("body_complete").asBoolean)
        assertEquals(88L, meta.get("like_count").asLong)
        assertEquals(88L, meta.getAsJsonObject("_std").get("like_count").asLong)
    }

    @Test
    fun defaultPolicyForThirdPartyPluginMergesStdInsteadOfWiping() {
        val repo = InMemoryRepo()
        val persistence = RecordPersistence(repo)

        val first = convertOk(
            PluginRecordDto(
                platform = "mastodon",
                recordType = "post",
                platformId = "mastodon_post_1",
                title = "Initial",
                content = "Full content",
                mergePolicy = "DEFAULT",
                stdMetadata = StandardMetadataDto(likeCount = 12L, ipLocation = "Tokyo", authorHeadline = "Dev")
            )
        )
        val partialUpdate = convertOk(
            PluginRecordDto(
                platform = "mastodon",
                recordType = "post",
                platformId = "mastodon_post_1",
                title = "",
                content = "",
                mergePolicy = "DEFAULT",
                stdMetadata = StandardMetadataDto(likeCount = 15L)
            )
        )

        persistence.persistCompleted(first, captureKey = "cap:m1")
        persistence.persistCompleted(partialUpdate, captureKey = "cap:m2")

        val merged = repo.find("mastodon_post_1")!!
        val std = JsonParser.parseString(merged.extraMetadata).asJsonObject.getAsJsonObject("_std")
        assertEquals(15L, std.get("like_count").asLong)
        assertEquals("Tokyo", std.get("ip_location").asString)
        assertEquals("Dev", std.get("author_headline").asString)
    }

    @Test
    fun doubanPatchDeepMergesStdWithoutWipingStarRatingAndWorksAcrossCapturesInChunk() {
        val repo = InMemoryRepo()
        val persistence = RecordPersistence(repo)
        val processing = CaptureProcessing(contextProvider = { null })

        // Capture 1: short comment arrives with placeholder numeric ID
        val interest = convertOk(
            PluginRecordDto(
                platform = "douban",
                recordType = "interest",
                platformId = "douban_interest_10",
                parentId = "douban_movie_1292052",
                title = "电影短评：1292052",
                content = "神作",
                extraMetadataJson = """{"subject_id":"1292052","subject_type":"movie"}""",
                stdMetadata = StandardMetadataDto(
                    likeCount = 33L,
                    starRating = 5.0,
                    groupTypeLabel = "电影短评"
                )
            )
        )
        // Capture 2: subject arrives in same chunk with deep _std patch
        val subject = convertOk(
            PluginRecordDto(
                platform = "douban",
                recordType = "subject",
                platformId = "douban_movie_1292052",
                title = "肖申克的救赎",
                content = "希望让人自由",
                extraMetadataJson = """{"subject_id":"1292052","subject_type":"movie","subject_title":"肖申克的救赎"}"""
            )
        )
        val patch = PluginRecordPatchDto(
            platform = "douban",
            matchParentId = "douban_movie_1292052",
            matchRecordType = "interest",
            setTitle = "电影短评：肖申克的救赎",
            mergeExtraJson = """{"subject_title":"肖申克的救赎","_std":{"group_title":"肖申克的救赎","ref_target":{"recordType":"subject","platformId":"douban_movie_1292052","title":"肖申克的救赎","subtitle":"电影短评"}}}"""
        )

        // Put patch in capture[0] targeting record persisted in capture[1] -> two-phase persist handles it!
        val cap0 = processing.complete(
            ParsedCapture(rawId = 1L, records = listOf(subject), patches = listOf(patch)),
            persistence
        )
        val cap1 = processing.complete(
            ParsedCapture(rawId = 2L, records = listOf(interest)),
            persistence
        )
        processing.persist(listOf(cap0, cap1), persistence)

        val updated = repo.find("douban_interest_10")!!
        assertEquals("电影短评：肖申克的救赎", updated.title)
        val std = JsonParser.parseString(updated.extraMetadata).asJsonObject.getAsJsonObject("_std")
        assertEquals("肖申克的救赎", std.get("group_title").asString)
        assertEquals(5.0, std.get("star_rating").asDouble, 0.001)
        assertEquals(33L, std.get("like_count").asLong)
        assertEquals("肖申克的救赎", std.getAsJsonObject("ref_target").get("title").asString)
    }

    @Test
    fun redditReadModeDeferredCorrelateDoesNotAdmitUnreadAndCorrelatesAcrossRequestsWithoutDuplicates() {
        val repo = InMemoryRepo()
        val persistence = RecordPersistence(repo)
        val processing = CaptureProcessing(contextProvider = { null })
        val now = System.currentTimeMillis()

        // 1. Unread feed scroll preview (bodyComplete = false, readVisits = empty)
        val unreadPreview = convertOk(
            PluginRecordDto(
                platform = "reddit",
                recordType = "post",
                platformId = "reddit_post_unread",
                title = "Unread",
                content = "Preview...",
                upsertOnly = true,
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = false,
                visitMode = "DEFERRED_CORRELATE",
                captureTime = now - 10_000L
            )
        )
        processing.persist(
            listOf(processing.complete(ParsedCapture(rawId = 1L, records = listOf(unreadPreview), upsertOnlyFlags = mapOf(0 to true)), persistence)),
            persistence
        )
        assertNull("Unread preview must not enter index", repo.find("reddit_post_unread"))
        assertEquals(0, repo.history.snapshots.size)

        // 2. Request A: Full post body arrives WITHOUT readVisits
        val fullPost = convertOk(
            PluginRecordDto(
                platform = "reddit",
                recordType = "post",
                platformId = "reddit_post_read1",
                title = "Read Post",
                content = "Full post body",
                upsertOnly = true,
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = true,
                visitMode = "DEFERRED_CORRELATE",
                captureTime = now - 5_000L,
                stdMetadata = StandardMetadataDto(score = 42L, useScoreMetric = true, commentsHasNextPage = true)
            )
        )
        processing.persist(
            listOf(processing.complete(ParsedCapture(rawId = 2L, records = listOf(fullPost), upsertOnlyFlags = mapOf(0 to true)), persistence)),
            persistence
        )
        // Not visited yet -> staged in pending, not yet in snapshots or index
        assertNull(repo.find("reddit_post_read1"))
        assertEquals(0, repo.history.snapshots.size)

        // 3. Request B: CommentForest readVisit arrives 2 seconds later
        val visit = DeferredReadVisit("reddit", "reddit_post_read1", "tok-abc", now - 3_000L)
        processing.persist(
            listOf(processing.complete(ParsedCapture(rawId = 3L, records = emptyList(), readVisits = listOf(visit)), persistence)),
            persistence
        )
        assertNotNull("Correlated post must be admitted to index", repo.find("reddit_post_read1"))
        assertEquals("Exactly 1 correlated snapshot", 1, repo.history.snapshots.size)
        assertEquals(true, replySectionPresentation(repo.find("reddit_post_read1")!!, 0).hasMore)

        // 4. Same-request body + visit creates exactly 1 snapshot (no duplicate raw:... snapshot)
        val sameReqPost = convertOk(
            PluginRecordDto(
                platform = "reddit",
                recordType = "post",
                platformId = "reddit_post_same",
                title = "Same Request Post",
                content = "Complete body",
                upsertOnly = true,
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = true,
                visitMode = "DEFERRED_CORRELATE",
                captureTime = now - 1_000L
            )
        )
        val sameVisit = DeferredReadVisit("reddit", "reddit_post_same", "tok-same", now - 1_000L)
        processing.persist(
            listOf(
                processing.complete(
                    ParsedCapture(rawId = 4L, records = listOf(sameReqPost), readVisits = listOf(sameVisit), upsertOnlyFlags = mapOf(0 to true)),
                    persistence
                )
            ),
            persistence
        )
        assertNotNull(repo.find("reddit_post_same"))
        assertEquals(1, repo.history.snapshots.count { it.identityId == "reddit_post_same" })
    }

    @Test
    fun nonZhihuDeclarativeAuxiliaryIsExcludedFromSnapshotStats() {
        val aux = convertOk(
            PluginRecordDto(
                platform = "quora",
                recordType = "question",
                platformId = "quora_question_1",
                title = "Auxiliary Question",
                content = "",
                mergePolicy = "NO_SNAPSHOT_AUXILIARY"
            )
        )
        assertTrue(isAuxiliaryNoSnapshot(aux))
        assertNull(decodeSnapshotStatsEntry(encodeSnapshotRecord(aux)))
    }

    @Test
    fun snapshotAndBackupPreserveGraphAndRawPluginMetadata() {
        val rec = UniversalRecord(
            id = 5L,
            platform = "twitter",
            recordType = "tweet",
            platformId = "twitter_tweet_999",
            title = "",
            content = "Hello",
            canonicalId = "twitter_status_999",
            rootId = "twitter_tweet_888",
            relationKind = "reply_to",
            extraMetadata = """{"_std":{"canonical_id":"twitter_status_999"}}"""
        )
        val decoded = decodeSnapshotRecord(encodeSnapshotRecord(rec))
        assertEquals("twitter_status_999", decoded.canonicalId)
        assertEquals("twitter_tweet_888", decoded.rootId)
        assertEquals("reply_to", decoded.relationKind)

        val backupLine = BackupArchiveFormat.encodeRecord(rec.toExportRecord())
        val fromBackup = decodeSnapshotRecord(backupLine)
        assertEquals("twitter_status_999", fromBackup.canonicalId)
        assertEquals("twitter_tweet_888", fromBackup.rootId)
        assertEquals("reply_to", fromBackup.relationKind)

        val raw = RawData(
            url = "https://example.com/api",
            json = "AQID",
            hostApp = "com.example.app",
            timestamp = 12345L,
            pluginId = "com.example.plugin",
            contentType = "application/x-protobuf",
            payloadEncoding = "base64"
        )
        val rawJson = JsonParser.parseString(BackupArchiveFormat.encodeRawData(raw.toExportRawData())).asJsonObject
        assertEquals("com.example.plugin", rawJson.get("pluginId").asString)
        assertEquals("application/x-protobuf", rawJson.get("contentType").asString)
        assertEquals("base64", rawJson.get("payloadEncoding").asString)

        // PendingRecordSnapshot decodes non-reddit platform from JSON
        val pending = PendingRecordSnapshot(
            key = "visit-content:hackernews:1",
            platformId = "hackernews_post_1",
            captureTime = 500L,
            recordJson = encodeSnapshotRecord(UniversalRecord(platform = "hackernews", recordType = "post", platformId = "hackernews_post_1"))
        )
        assertEquals("hackernews", pending.toSnapshot().platform)
    }

    @Test
    fun bilibiliAndPiliPlusCoexistInRegistryPreservingOfficialDefaultPackage() {
        val biliPlugin = InstalledPlugin(
            pluginId = "com.melonhu.indexrecord.plugin.bilibili",
            packageName = "com.melonhu.indexrecord.plugin.bilibili",
            serviceClassName = "BiliService",
            versionName = "1.0",
            versionCode = 1,
            signingCertSha256 = "AA",
            trustLevel = PluginTrustLevel.OFFICIAL,
            manifest = PluginManifest(
                pluginId = "com.melonhu.indexrecord.plugin.bilibili",
                name = "Bilibili记录插件",
                capabilities = PluginCapabilities(requiresNativeHook = false),
                platforms = listOf(
                    PlatformDescriptor(
                        platformId = "bilibili",
                        displayName = "Bilibili",
                        defaultPackage = "tv.danmaku.bili",
                        targetPackages = listOf(
                            TargetPackageDescriptor("tv.danmaku.bili", "Bilibili"),
                            TargetPackageDescriptor("com.bilibili.app.in", "Bilibili 国际版")
                        ),
                        recordTypes = listOf(RecordTypeDescriptor("video", "视频", role = "PRIMARY"))
                    )
                )
            ),
            declaredPermissions = emptyList(),
            hasInternetPermission = false,
            enabled = true,
            rootPullAuthorized = true,
            trustConfirmed = true,
            protocolCompatible = true,
            circuitOpen = false,
            consecutiveFailures = 0,
            lastError = null,
            runtimeStatus = PluginRuntimeStatus(reachable = false)
        )
        val piliPlugin = biliPlugin.copy(
            pluginId = "com.melonhu.indexrecord.plugin.piliplus",
            packageName = "com.melonhu.indexrecord.plugin.piliplus",
            manifest = PluginManifest(
                pluginId = "com.melonhu.indexrecord.plugin.piliplus",
                name = "PiliPlus记录插件",
                capabilities = PluginCapabilities(requiresNativeHook = true),
                platforms = listOf(
                    PlatformDescriptor(
                        platformId = "bilibili",
                        displayName = "Bilibili",
                        defaultPackage = "com.example.piliplus",
                        targetPackages = listOf(TargetPackageDescriptor("com.example.piliplus", "PiliPlus")),
                        recordTypes = listOf(RecordTypeDescriptor("video", "视频", role = "PRIMARY"))
                    )
                )
            )
        )

        // Unreachable plugin must NOT falsely report ACTIVE healthState
        assertEquals(PluginHealthState.UNKNOWN_UNREACHABLE, biliPlugin.healthState)

        DynamicPlatformRegistry.update(listOf(piliPlugin, biliPlugin), emptyMap())
        assertEquals("tv.danmaku.bili", PlatformCatalog.defaultPackage("bilibili"))
        val mergedTargets = DynamicPlatformRegistry.current.descriptor("bilibili")!!.targetPackages.map { it.packageName }.toSet()
        assertEquals(setOf("tv.danmaku.bili", "com.bilibili.app.in", "com.example.piliplus"), mergedTargets)
    }

    @Test
    fun hostDecouplingChecksManifestSchemesStdImagesRoleFallbackAndNullSafety() {
        // 1. ManifestCodec safely rejects explicit nulls and invalid hex colors without NPE
        val nullJson = """{"pluginId":"com.example.p","name":"P","platforms":null}"""
        assertTrue(PluginManifestCodec.decodeAndValidate(nullJson) is PluginManifestCodec.DecodeResult.Invalid)
        val badColor = """{"schemaVersion":1,"protocolVersion":1,"pluginId":"com.example.p","name":"P","platforms":[{"platformId":"demo","displayName":"Demo","brandColor":"not-a-color","targetPackages":[{"packageName":"com.example.app"}],"recordTypes":[{"type":"post","role":"PRIMARY"}]}]}"""
        assertTrue(PluginManifestCodec.decodeAndValidate(badColor) is PluginManifestCodec.DecodeResult.Invalid)

        // 2. Self-describing _std.record_role preserves third-party primary visibility even when plugin is uninstalled
        val manifest = PluginManifest(
            pluginId = "com.example.demo",
            name = "Demo",
            platforms = listOf(
                PlatformDescriptor(
                    platformId = "demo",
                    displayName = "DemoApp",
                    defaultPackage = "com.example.demoapp",
                    targetPackages = listOf(TargetPackageDescriptor("com.example.demoapp", "DemoApp")),
                    recordTypes = listOf(RecordTypeDescriptor("article", "专栏", role = "PRIMARY")),
                    deepLinkSchemes = listOf("demoapp", "https")
                )
            )
        )
        val converted = (PluginRecordConverter.convert(
            PluginRecordDto(
                platform = "demo",
                recordType = "article",
                platformId = "demo_article_1",
                title = "Hello",
                content = "Body",
                sourceUrl = "demoapp://article/1",
                stdMetadata = StandardMetadataDto(
                    coverUrl = "https://cdn.example.com/cover.jpg",
                    images = listOf("https://cdn.example.com/pic1.jpg")
                )
            ),
            manifest
        ) as PluginRecordConverter.ConversionResult.Ok).converted.record

        // Plugin uninstalled -> DynamicPlatformRegistry empty -> still recognized as PRIMARY via _std.record_role
        DynamicPlatformRegistry.update(emptyList(), emptyMap())
        assertTrue(RecordContentPolicy.isPrimaryContent(converted))

        // 3. ImageSearchProcessor extracts _std cover_url & images
        val extractedUrls = ImageSearchProcessor.extractImageUrls(converted)
        assertTrue("https://cdn.example.com/cover.jpg" in extractedUrls)
        assertTrue("https://cdn.example.com/pic1.jpg" in extractedUrls)

        // 4. RecordSourceLink honors manifest deepLinkSchemes
        DynamicPlatformRegistry.update(
            listOf(
                InstalledPlugin(
                    pluginId = manifest.pluginId,
                    packageName = manifest.pluginId,
                    serviceClassName = "S",
                    versionName = "1.0",
                    versionCode = 1,
                    signingCertSha256 = "AA",
                    trustLevel = PluginTrustLevel.OFFICIAL,
                    manifest = manifest,
                    declaredPermissions = emptyList(),
                    hasInternetPermission = false,
                    enabled = true,
                    rootPullAuthorized = true,
                    trustConfirmed = true,
                    protocolCompatible = true,
                    circuitOpen = false,
                    consecutiveFailures = 0,
                    lastError = null
                )
            ),
            emptyMap()
        )
        val link = resolveRecordSourceLink(converted)
        assertNotNull(link)
        assertEquals(SourceLinkMode.APP_SCHEME, link!!.mode)
        assertEquals("demoapp://article/1", link.url)

        // 5. Cross-platform patches & readVisits are rejected by CaptureProcessing.decodeItemResult
        val processing = CaptureProcessing(contextProvider = { null })
        val decoded = processing.decodeItemResult(
            rawId = 99L,
            dto = PluginItemResultDto(
                rawId = 99L,
                status = "SUCCESS",
                patches = listOf(
                    PluginRecordPatchDto(platform = "zhihu", platformId = "zhihu_question_1", setTitle = "Hijacked")
                ),
                readVisits = listOf(
                    PluginReadVisitDto(platform = "reddit", postId = "reddit_post_1", token = "t", captureTime = 1L)
                )
            ),
            manifest = manifest
        )
        assertTrue("Cross-platform patch must be rejected", decoded.patches.isEmpty())
        assertTrue("Cross-platform readVisit must be rejected", decoded.readVisits.isEmpty())

        // 6. ForumRecordMetadata per-field legacy fallback works when _std lacks floor_number
        val mixedTieba = UniversalRecord(
            platform = "tieba",
            recordType = "floor",
            platformId = "tieba_post_200",
            extraMetadata = """{"floor":3,"sub_floor":5,"_std":{"forum_name":"图拉丁","forum_suffix":"吧","thread_title":"标题"}}"""
        )
        val forumMeta = ForumRecordMetadata.from(mixedTieba)
        assertEquals("图拉丁", forumMeta.forumName)
        assertEquals(3L, forumMeta.floorNumber)
        assertEquals(5L, forumMeta.subFloorNumber)

        // 7. History diff hides raw _std envelope noise
        val before = UniversalRecord(platform = "zhihu", recordType = "answer", platformId = "zhihu_answer_1", content = "Hi", extraMetadata = """{"voteup_count":10}""")
        val after = before.copy(extraMetadata = """{"voteup_count":10,"_std":{"like_count":10,"merge_policy":"DEFAULT"}}""")
        val diffs = historyMetadataChanges(before.extraMetadata, after.extraMetadata, "zhihu")
        assertTrue("Internal _std addition must not emit noisy diffs: $diffs", diffs.isEmpty())
    }

    private fun convertOk(dto: PluginRecordDto): UniversalRecord {
        val result = PluginRecordConverter.convert(dto, null)
        assertTrue("Expected Ok, got $result", result is PluginRecordConverter.ConversionResult.Ok)
        return (result as PluginRecordConverter.ConversionResult.Ok).converted.record
    }

    private class InMemorySnapshotStorage : RecordSnapshotStorage {
        val snapshots = mutableListOf<RecordSnapshot>()
        private val pendingSnapshots = mutableListOf<PendingRecordSnapshot>()
        override fun contains(key: String): Boolean = snapshots.any { it.key == key }
        override fun findByKey(key: String): RecordSnapshot? = snapshots.firstOrNull { it.key == key }
        override fun hasIdentity(identity: RecordIdentity): Boolean =
            snapshots.any { it.platform == identity.platform && it.identityId == identity.contentId }
        override fun append(snapshot: RecordSnapshot) { snapshots.add(snapshot) }
        override fun findDeferredVisit(key: String): RecordSnapshot? =
            snapshots.firstOrNull { it.key.startsWith("$key:source:") }
        override fun hasDeferredVisitSource(identity: RecordIdentity, sourceKey: String): Boolean =
            snapshots.any { it.platform == identity.platform && it.identityId == identity.contentId && it.key.endsWith(":source:$sourceKey") }
        override fun deferredVisitsNear(identity: RecordIdentity, prefix: String, time: Long): List<RecordSnapshot> =
            snapshots.filter { it.platform == identity.platform && it.identityId == identity.contentId && it.key.startsWith(prefix) }
        override fun findPending(key: String) = pendingSnapshots.firstOrNull { it.key == key }
        override fun putPending(snapshot: PendingRecordSnapshot) {
            pendingSnapshots.removeAll { it.key == snapshot.key }
            pendingSnapshots.add(snapshot)
        }
        override fun pending(): List<PendingRecordSnapshot> = pendingSnapshots.toList()
        override fun removePending(snapshot: PendingRecordSnapshot) { pendingSnapshots.removeAll { it.key == snapshot.key } }
    }

    private class InMemoryRepo : RecordRepository {
        val records = LinkedHashMap<String, UniversalRecord>()
        override val history = InMemorySnapshotStorage()
        override fun find(platformId: String): UniversalRecord? = records[platformId]?.copy()
        override fun findByCanonicalId(canonicalId: String): UniversalRecord? =
            records.values.firstOrNull { it.canonicalId == canonicalId }?.copy()
        override fun children(parentId: String): List<UniversalRecord> =
            records.values.filter { it.parentId == parentId }.map { it.copy() }
        override fun findUnbound(platform: String, recordType: String): List<UniversalRecord> =
            records.values.filter { it.platform == platform && it.recordType == recordType && it.parentId.isBlank() }.map { it.copy() }
        override fun findIds(platformIds: List<String>): List<UniversalRecord> =
            platformIds.mapNotNull { records[it]?.copy() }
        override fun put(record: UniversalRecord) {
            records[record.platformId] = record.copy()
        }
    }
}
