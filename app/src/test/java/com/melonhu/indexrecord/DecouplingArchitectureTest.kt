package com.melonhu.indexrecord

import com.melonhu.indexrecord.data.model.CollectionDetailMetadata
import com.melonhu.indexrecord.data.model.ForumRecordMetadata
import com.melonhu.indexrecord.data.model.QaCollectionMetadata
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.repository.assembleCollectionSnapshot
import com.melonhu.indexrecord.data.repository.assembleForumThreadSnapshot
import com.melonhu.indexrecord.data.repository.resolveDeclaredRootId
import com.melonhu.indexrecord.logic.DeferredReadVisit
import com.melonhu.indexrecord.logic.PluginRecordConverter
import com.melonhu.indexrecord.logic.RecordPersistence
import com.melonhu.indexrecord.logic.RecordRepository
import com.melonhu.indexrecord.logic.RecordSnapshotStorage
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.InfoRowDto
import com.melonhu.indexrecord.plugin.LayoutTemplate
import com.melonhu.indexrecord.plugin.PlatformDescriptor
import com.melonhu.indexrecord.plugin.PluginRecordDto
import com.melonhu.indexrecord.plugin.PluginRecordPatchDto
import com.melonhu.indexrecord.plugin.QaAnswerRefDto
import com.melonhu.indexrecord.plugin.QaCollectionMetaDto
import com.melonhu.indexrecord.plugin.QaTopicRefDto
import com.melonhu.indexrecord.plugin.RecordTypeDescriptor
import com.melonhu.indexrecord.plugin.ReferenceTargetDto
import com.melonhu.indexrecord.plugin.RelatedFilterTabDescriptor
import com.melonhu.indexrecord.plugin.StandardMetadataDto
import com.melonhu.indexrecord.plugin.SubjectCollectionMetaDto
import com.melonhu.indexrecord.presentation.HomeRecordGroupKind
import com.melonhu.indexrecord.presentation.homeRecordGroupPresentation
import com.melonhu.indexrecord.presentation.recordHeaderPresentation
import com.melonhu.indexrecord.presentation.recordStatistics
import com.melonhu.indexrecord.presentation.resolveReferenceTarget
import com.melonhu.indexrecord.presentation.StatisticsSurface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that completely unknown third-party platforms ("steam", "quora", "v2ex", "hackernews")
 * work end-to-end across routing, UI archetypes, badges, home grouping, graph queries,
 * declarative merge policies, generic patches, and deferred visit correlation without any
 * hardcoded platform branch in the host.
 */
class DecouplingArchitectureTest {

    @After
    fun resetRegistry() {
        DynamicPlatformRegistry.update(emptyList(), emptyMap())
    }

    @Test
    fun manifestDrivesRoutingBadgesTabsAndHomeGroupingForThirdPartyPlatform() {
        val steam = PlatformDescriptor(
            platformId = "steam",
            displayName = "Steam",
            brandColor = "#1B2838",
            badgeBgColor = "#171A21",
            badgeTextColor = "#C7D5E0",
            relatedFilterTabs = listOf(
                RelatedFilterTabDescriptor("review", "评测"),
                RelatedFilterTabDescriptor("guide", "指南")
            ),
            recordTypes = listOf(
                RecordTypeDescriptor("game", "游戏", layoutTemplate = "subject_collection"),
                RecordTypeDescriptor("review", "评测", layoutTemplate = "standard", homeGroupKind = "COLLECTION_ITEMS")
            )
        )
        val quora = PlatformDescriptor(
            platformId = "quora",
            displayName = "Quora",
            recordTypes = listOf(
                RecordTypeDescriptor("question", "问题", layoutTemplate = "qa_question"),
                RecordTypeDescriptor("answer", "回答", layoutTemplate = "standard", homeGroupKind = "ANSWERS")
            )
        )
        val v2ex = PlatformDescriptor(
            platformId = "v2ex",
            displayName = "V2EX",
            recordTypes = listOf(
                RecordTypeDescriptor("thread", "主题", layoutTemplate = "forum_thread"),
                RecordTypeDescriptor("floor", "附言", layoutTemplate = "forum_thread"),
                RecordTypeDescriptor("comment", "回复", layoutTemplate = "forum_thread")
            )
        )
        DynamicPlatformRegistry.update(
            emptyList(),
            mapOf("steam" to steam, "quora" to quora, "v2ex" to v2ex)
        )

        assertEquals(LayoutTemplate.SUBJECT_COLLECTION, DynamicPlatformRegistry.layoutTemplateFor("steam", "game"))
        assertEquals(LayoutTemplate.QA_QUESTION, DynamicPlatformRegistry.layoutTemplateFor("quora", "question"))
        assertEquals(LayoutTemplate.FORUM_THREAD, DynamicPlatformRegistry.layoutTemplateFor("v2ex", "thread"))
        assertEquals(LayoutTemplate.FORUM_THREAD, DynamicPlatformRegistry.layoutTemplateFor("v2ex", "comment"))

        val badgeColors = DynamicPlatformRegistry.badgeColorsFor("steam")
        assertEquals(0xFF171A21L to 0xFFC7D5E0L, badgeColors)

        val tabs = DynamicPlatformRegistry.relatedFilterTabsFor("steam")
        assertEquals(listOf("review" to "评测", "guide" to "指南"), tabs.map { it.recordType to it.label })

        val reviewRec = convertOk(
            PluginRecordDto(
                platform = "steam",
                recordType = "review",
                platformId = "steam_review_42",
                parentId = "steam_game_1091500",
                relationKind = "BELONGS_TO_SUBJECT",
                title = "游戏评测：赛博朋克 2077",
                content = "夜之城太棒了",
                stdMetadata = StandardMetadataDto(
                    groupTitle = "赛博朋克 2077",
                    groupTypeLabel = "游戏评测",
                    starRating = 4.5,
                    refTarget = ReferenceTargetDto("game", "steam_game_1091500", "赛博朋克 2077", "RPG")
                )
            )
        )
        val group = homeRecordGroupPresentation(reviewRec)
        assertNotNull(group)
        assertEquals(HomeRecordGroupKind.INTERESTS, group!!.kind)
        assertEquals("赛博朋克 2077", group.title)
        assertEquals("Steam · 游戏评测", group.badgeText)
        assertEquals(RecordIdentity.of("steam", "steam_game_1091500"), group.target)

        val ref = resolveReferenceTarget(reviewRec, reviewRec.directRelation()!!)
        assertNotNull(ref)
        assertEquals("game", ref!!.recordType)
        assertEquals("赛博朋克 2077", ref.title)

        val header = recordHeaderPresentation(reviewRec)
        assertEquals(4.5, header.starCount, 0.001)
    }

    @Test
    fun archetypeMetadataDecodesDeclarativeStdForSubjectQaAndForum() {
        val game = convertOk(
            PluginRecordDto(
                platform = "steam",
                recordType = "game",
                platformId = "steam_game_1091500",
                title = "Cyberpunk 2077",
                content = "Open-world RPG",
                stdMetadata = StandardMetadataDto(
                    subject = SubjectCollectionMetaDto(
                        title = "赛博朋克 2077",
                        originalTitle = "Cyberpunk 2077",
                        subtypeLabel = "游戏",
                        year = "2020",
                        ratingLabel = "Steam 评分",
                        ratingBadge = "特别好评",
                        ratingValue = 8.9,
                        ratingStars = 4.5,
                        ratingCount = 650000L,
                        genres = listOf("RPG", "开放世界"),
                        infoRows = listOf(InfoRowDto("开发商", "CD PROJEKT RED"))
                    )
                )
            )
        )
        val subjectMeta = CollectionDetailMetadata.from(game)
        assertEquals("赛博朋克 2077", subjectMeta.title)
        assertEquals("Steam 评分", subjectMeta.ratingLabel)
        assertEquals("特别好评", subjectMeta.ratingBadge)
        assertEquals(8.9, subjectMeta.ratingValue, 0.001)
        assertEquals(listOf("开发商" to "CD PROJEKT RED"), subjectMeta.infoRows.map { it.label to it.value })

        val question = convertOk(
            PluginRecordDto(
                platform = "quora",
                recordType = "question",
                platformId = "quora_question_99",
                title = "Why is Kotlin popular?",
                stdMetadata = StandardMetadataDto(
                    qa = QaCollectionMetaDto(
                        excerpt = "Curious about Android & KMP.",
                        topics = listOf(QaTopicRefDto("t1", "Kotlin")),
                        answerRefs = listOf(
                            QaAnswerRefDto(
                                id = "a1",
                                targetPlatformId = "quora_answer_a1",
                                excerpt = "Null safety and coroutines.",
                                voteupCount = 120L,
                                authorName = "Alice"
                            )
                        )
                    )
                )
            )
        )
        val qaMeta = QaCollectionMetadata.from(question)
        assertEquals("Curious about Android & KMP.", qaMeta.excerpt)
        assertEquals(1, qaMeta.topics.size)
        assertEquals("quora_answer_a1", qaMeta.answerRefs.single().targetPlatformId)

        val thread = convertOk(
            PluginRecordDto(
                platform = "v2ex",
                recordType = "thread",
                platformId = "v2ex_thread_10",
                title = "聊聊插件解耦",
                content = "主帖内容",
                stdMetadata = StandardMetadataDto(forumName = "程序员", forumSuffix = "节点")
            )
        )
        val floor2 = convertOk(
            PluginRecordDto(
                platform = "v2ex",
                recordType = "floor",
                platformId = "v2ex_floor_20",
                parentId = "v2ex_thread_10",
                rootId = "v2ex_thread_10",
                relationKind = "FLOOR_IN_THREAD",
                content = "二楼内容",
                stdMetadata = StandardMetadataDto(forumName = "程序员", forumSuffix = "节点", floorNumber = 2L)
            )
        )
        val reply = convertOk(
            PluginRecordDto(
                platform = "v2ex",
                recordType = "comment",
                platformId = "v2ex_comment_30",
                parentId = "v2ex_floor_20",
                rootId = "v2ex_thread_10",
                relationKind = "REPLY_TO",
                content = "赞同二楼",
                stdMetadata = StandardMetadataDto(subFloorNumber = 1L, replyToName = "二楼楼主")
            )
        )
        assertEquals("程序员节点", ForumRecordMetadata.from(thread).displayForumBadge)
        assertEquals("v2ex_thread_10", resolveDeclaredRootId(reply))

        val store = listOf(thread, floor2, reply).associateBy { it.platformId }
        val snap = assembleForumThreadSnapshot(
            record = thread,
            find = store::get,
            children = { ids -> store.values.filter { it.parentId in ids } }
        )
        assertEquals("v2ex_thread_10", snap.thread?.platformId)
        assertEquals(listOf("v2ex_floor_20"), snap.floors.map { it.platformId })
        assertEquals(listOf("v2ex_comment_30"), snap.repliesByParent["v2ex_floor_20"]?.map { it.platformId })
    }

    @Test
    fun collectionSnapshotMatchesExplicitBelongsToSubjectForThirdPartyPlatform() {
        val game = convertOk(
            PluginRecordDto(platform = "steam", recordType = "game", platformId = "steam_game_1", title = "Hades")
        )
        val review = convertOk(
            PluginRecordDto(
                platform = "steam",
                recordType = "review",
                platformId = "steam_review_1",
                parentId = "steam_game_1",
                relationKind = "BELONGS_TO_SUBJECT",
                content = "Roguelike 神作"
            )
        )
        val snap = assembleCollectionSnapshot(game, { game }, { listOf(review) })
        assertEquals("steam_game_1", snap.record.platformId)
        assertEquals(listOf("steam_review_1"), snap.relatedRecords.map { it.platformId })
    }

    @Test
    fun declarativeMergePoliciesPatchesAndDeferredVisitsWorkWithoutPlatformHardcoding() {
        val repo = InMemoryRepo()
        val persistence = RecordPersistence(repo)

        // 1. PRESERVE_FULL_BODY keeps full body over truncated preview
        val full = convertOk(
            PluginRecordDto(
                platform = "hackernews",
                recordType = "post",
                platformId = "hackernews_post_1",
                title = "Show HN",
                content = "Full detailed article body text.",
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = true,
                captureTime = 1000L
            )
        )
        persistence.persistCompleted(full, captureKey = "cap:1")
        val truncated = convertOk(
            PluginRecordDto(
                platform = "hackernews",
                recordType = "post",
                platformId = "hackernews_post_1",
                title = "Show HN",
                content = "Short...",
                mergePolicy = "PRESERVE_FULL_BODY",
                bodyComplete = false,
                captureTime = 2000L
            )
        )
        persistence.persistCompleted(truncated, captureKey = "cap:2")
        assertEquals("Full detailed article body text.", repo.find("hackernews_post_1")?.content)

        // 2. NO_SNAPSHOT_AUXILIARY does not append snapshot history
        val aux = convertOk(
            PluginRecordDto(
                platform = "quora",
                recordType = "question",
                platformId = "quora_question_7",
                title = "Aux Question",
                mergePolicy = "NO_SNAPSHOT_AUXILIARY"
            )
        )
        val snapsBefore = repo.history.snapshots.size
        persistence.persistCompleted(aux, captureKey = "cap:aux")
        assertEquals(snapsBefore, repo.history.snapshots.size)

        // 3. _std.qa deep union-merge preserves answerRefs across captures
        val q1 = convertOk(
            PluginRecordDto(
                platform = "quora",
                recordType = "question",
                platformId = "quora_question_8",
                title = "Deep Merge Q",
                mergePolicy = "MERGE_EXTRA_NON_EMPTY",
                stdMetadata = StandardMetadataDto(
                    qa = QaCollectionMetaDto(
                        answerRefs = listOf(QaAnswerRefDto(id = "a1", targetPlatformId = "quora_answer_a1", voteupCount = 10))
                    )
                )
            )
        )
        val q2 = convertOk(
            PluginRecordDto(
                platform = "quora",
                recordType = "question",
                platformId = "quora_question_8",
                title = "Deep Merge Q",
                mergePolicy = "MERGE_EXTRA_NON_EMPTY",
                stdMetadata = StandardMetadataDto(
                    qa = QaCollectionMetaDto(
                        answerRefs = listOf(QaAnswerRefDto(id = "a2", targetPlatformId = "quora_answer_a2", voteupCount = 25))
                    )
                )
            )
        )
        persistence.persistCompleted(q1, captureKey = "cap:q1")
        persistence.persistCompleted(q2, captureKey = "cap:q2")
        val mergedQa = QaCollectionMetadata.from(repo.find("quora_question_8")!!)
        assertEquals(setOf("a1", "a2"), mergedQa.answerRefs.map { it.id }.toSet())

        // 4. Enhanced generic applyPatch (matchParentId + unbound matchExtraKey)
        val child = convertOk(
            PluginRecordDto(
                platform = "steam",
                recordType = "review",
                platformId = "steam_review_99",
                parentId = "steam_game_500",
                title = "游戏评测",
                content = "好玩"
            )
        )
        persistence.persistCompleted(child, captureKey = "cap:child")
        persistence.applyPatch(
            PluginRecordPatchDto(
                platform = "steam",
                matchParentId = "steam_game_500",
                matchRecordType = "review",
                setTitle = "游戏评测：黑神话悟空"
            )
        )
        assertEquals("游戏评测：黑神话悟空", repo.find("steam_review_99")?.title)

        val unboundAnswer = convertOk(
            PluginRecordDto(
                platform = "quora",
                recordType = "answer",
                platformId = "quora_answer_50",
                title = "Q",
                content = "A",
                extraMetadataJson = """{"question_id":"8"}"""
            )
        )
        persistence.persistCompleted(unboundAnswer, captureKey = "cap:ua")
        persistence.applyPatch(
            PluginRecordPatchDto(
                platform = "quora",
                matchRecordType = "answer",
                matchExtraKey = "question_id",
                matchExtraValue = "8",
                fillMissingParentId = "quora_question_8"
            )
        )
        assertEquals("quora_question_8", repo.find("quora_answer_50")?.parentId)

        // 5. Generic DeferredVisitCorrelator works for non-Reddit platform
        val hnPost = convertOk(
            PluginRecordDto(
                platform = "hackernews",
                recordType = "post",
                platformId = "hackernews_post_77",
                title = "Deferred Post",
                content = "Body ready",
                bodyComplete = true,
                visitMode = "DEFERRED_CORRELATE",
                captureTime = 5000L,
                stdMetadata = StandardMetadataDto(score = 99L, useScoreMetric = true)
            )
        )
        persistence.captureDeferredVisits(
            rawId = 101L,
            records = listOf(hnPost),
            visits = listOf(DeferredReadVisit("hackernews", "hackernews_post_77", "tok1", 5000L)),
            now = 5000L
        )
        assertTrue(repo.history.snapshots.any { it.platform == "hackernews" && it.identityId == "hackernews_post_77" })

        val stats = recordStatistics(hnPost, StatisticsSurface.LIST)
        assertEquals("得分", stats.first().label)
        assertEquals("99", stats.first().text)
    }

    private fun convertOk(dto: PluginRecordDto): UniversalRecord {
        val result = PluginRecordConverter.convert(dto, null)
        assertTrue("Expected Ok, got $result", result is PluginRecordConverter.ConversionResult.Ok)
        return (result as PluginRecordConverter.ConversionResult.Ok).converted.record
    }

    private class InMemorySnapshotStorage : RecordSnapshotStorage {
        val snapshots = mutableListOf<RecordSnapshot>()
        private val pendingSnapshots = mutableListOf<com.melonhu.indexrecord.data.model.PendingRecordSnapshot>()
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
        override fun putPending(snapshot: com.melonhu.indexrecord.data.model.PendingRecordSnapshot) {
            pendingSnapshots.removeAll { it.key == snapshot.key }
            pendingSnapshots.add(snapshot)
        }
        override fun pending() = pendingSnapshots.toList()
        override fun removePending(snapshot: com.melonhu.indexrecord.data.model.PendingRecordSnapshot) {
            pendingSnapshots.removeAll { it.key == snapshot.key }
        }
    }

    private class InMemoryRepo : RecordRepository {
        private val map = LinkedHashMap<String, UniversalRecord>()
        private var nextId = 1L
        override val history = InMemorySnapshotStorage()
        override fun find(platformId: String): UniversalRecord? = map[platformId]?.copy()
        override fun children(parentId: String): List<UniversalRecord> = map.values.filter { it.parentId == parentId }.map { it.copy() }
        override fun findUnbound(platform: String, recordType: String): List<UniversalRecord> =
            map.values.filter { it.platform == platform && it.recordType == recordType && it.parentId.isBlank() }.map { it.copy() }
        override fun findIds(platformIds: List<String>): List<UniversalRecord> = platformIds.mapNotNull { map[it]?.copy() }
        override fun put(record: UniversalRecord) {
            if (record.id == 0L) record.id = nextId++
            map[record.platformId] = record.copy()
        }
    }
}
