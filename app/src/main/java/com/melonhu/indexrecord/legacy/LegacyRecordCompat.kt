package com.melonhu.indexrecord.legacy

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.BilibiliTopic
import com.melonhu.indexrecord.data.model.CollectionDetailMetadata
import com.melonhu.indexrecord.data.model.CollectionInfoRow
import com.melonhu.indexrecord.data.model.DoubanSubjectMetadata
import com.melonhu.indexrecord.data.model.NeteaseThread
import com.melonhu.indexrecord.data.model.QaAnswerRef
import com.melonhu.indexrecord.data.model.QaCollectionMetadata
import com.melonhu.indexrecord.data.model.QaTopicRef
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordIdentityKind
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.TiebaMetadata
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.ForumRecordMetadata
import com.melonhu.indexrecord.data.model.bilibiliTopic
import com.melonhu.indexrecord.data.model.neteaseThread
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.data.model.toEntity
import com.melonhu.indexrecord.plugin.LayoutTemplate
import com.melonhu.indexrecord.plugin.RelatedFilterTabDescriptor
import com.melonhu.indexrecord.presentation.EngagementMetadata
import com.melonhu.indexrecord.presentation.PlatformMetadataAdapters
import com.melonhu.indexrecord.presentation.optionalEngagementCount
import okhttp3.HttpUrl

/**
 * Isolated read-only compatibility layer for pre-decoupling ObjectBox rows
 * (rows lacking `_std`, `canonicalId`, `rootId`, or `relationKind`).
 *
 * New plugin captures should emit standard `_std` metadata, explicit `canonicalId`/`rootId`/`relationKind`,
 * and manifest descriptors so they never depend on any branch in this file.
 */
internal object LegacyRecordCompat {

    fun inferLayoutTemplate(platform: String, recordType: String): LayoutTemplate = when {
        platform == "tieba" && recordType in setOf("lou", "floor", "comment") -> LayoutTemplate.FORUM_THREAD
        platform == "zhihu" && recordType == "question" -> LayoutTemplate.QA_QUESTION
        platform == "douban" && recordType == "subject" -> LayoutTemplate.SUBJECT_COLLECTION
        else -> LayoutTemplate.STANDARD
    }

    fun inferLegacyIdentityKind(platform: String, contentId: String): RecordIdentityKind = when {
        platform == "reddit" && contentId.startsWith("reddit_comment_") -> RecordIdentityKind.COMMENT
        platform == "reddit" && contentId.startsWith("reddit_post_") -> RecordIdentityKind.POST
        platform == "coolapk" && contentId.startsWith("coolapk_comment_") -> RecordIdentityKind.COMMENT
        platform == "hupu" && contentId.startsWith("hupu_comment_") -> RecordIdentityKind.COMMENT
        platform == "hupu" && contentId.startsWith("hupu_post_") -> RecordIdentityKind.POST
        platform == "xiaoheihe" && contentId.startsWith("xiaoheihe_comment_") -> RecordIdentityKind.COMMENT
        platform == "xiaoheihe" && contentId.startsWith("xiaoheihe_post_") -> RecordIdentityKind.POST
        platform == "nga" && contentId.startsWith("nga_comment_") -> RecordIdentityKind.COMMENT
        platform == "nga" && contentId.startsWith("nga_post_") -> RecordIdentityKind.POST
        platform == "bilibili" && BilibiliTopic.fromCommentId(contentId) != null -> RecordIdentityKind.COMMENT
        platform == "bilibili" && (contentId.startsWith("bilibili_video_") || contentId.startsWith("bilibili_opus_")) ->
            RecordIdentityKind.POST
        platform == "netease" && NeteaseThread.fromCommentId(contentId) != null -> RecordIdentityKind.COMMENT
        platform == "netease" && (
            contentId.startsWith("netease_song_") ||
            contentId.startsWith("netease_playlist_") ||
            contentId.startsWith("netease_album_") ||
            contentId.startsWith("netease_program_")
        ) -> RecordIdentityKind.POST
        else -> RecordIdentityKind.CONTENT
    }

    fun inferLegacyCanonicalId(platform: String, platformId: String): String = when {
        platform == "twitter" && platformId.startsWith("twitter_tweet_") ->
            "twitter_status_" + platformId.removePrefix("twitter_tweet_")
        platform == "twitter" && platformId.startsWith("twitter_comment_") ->
            "twitter_status_" + platformId.removePrefix("twitter_comment_")
        platform == "coolapk" && (
            platformId.startsWith("coolapk_feed_") ||
            platformId.startsWith("coolapk_rating_") ||
            platformId.startsWith("coolapk_article_")
        ) -> "coolapk_feed_" + platformId.substringAfterLast('_')
        else -> platformId
    }

    fun inferLegacyStorageIds(platform: String, contentId: String): Set<String> = when {
        platform == "twitter" && contentId.startsWith("twitter_status_") -> {
            val id = contentId.removePrefix("twitter_status_")
            linkedSetOf("twitter_tweet_$id", "twitter_comment_$id")
        }
        platform == "coolapk" && contentId.startsWith("coolapk_feed_") -> {
            val id = contentId.removePrefix("coolapk_feed_")
            linkedSetOf("coolapk_feed_$id", "coolapk_rating_$id", "coolapk_article_$id")
        }
        else -> setOf(contentId)
    }

    fun inferLegacyRelation(record: RecordContent, target: RecordIdentity): RecordRelation? = when {
        record.platform == "zhihu" && record.recordType == "answer" && record.parentId.startsWith("zhihu_question_") ->
            RecordRelation.AnswerToQuestion(target)
        record.platform == "coolapk" && record.recordType == "answer" && record.parentId.startsWith("coolapk_question_") ->
            RecordRelation.AnswerToQuestion(target)
        record.platform == "douban" && record.recordType != "comment" && record.parentId.startsWith("douban_") ->
            RecordRelation.BelongsToSubject(target)
        record.platform == "tieba" && record.recordType == "floor" -> RecordRelation.FloorInThread(target)
        record.platform == "bilibili" && record.recordType == "comment" -> BilibiliTopic.fromCommentId(record.platformId)
            ?.takeIf { record.parentId != record.platformId && (record.parentId == it.parentId || it.ownsCommentId(record.parentId)) }
            ?.let { RecordRelation.ReplyTo(target) }
        record.platform == "netease" && record.recordType == "comment" -> NeteaseThread.fromCommentId(record.platformId)
            ?.takeIf { record.parentId != record.platformId && (record.parentId == it.parentId || it.ownsCommentId(record.parentId)) }
            ?.let { RecordRelation.ReplyTo(target) }
        record.recordType == "comment" -> RecordRelation.ReplyTo(target)
        record.platform in setOf("weibo", "threads", "bluesky") -> RecordRelation.ReferencesContent(target)
        else -> null
    }

    fun inferLegacyRootId(record: RecordContent): String? = when (record.platform) {
        "bilibili" -> record.bilibiliTopic()?.parentId
        "netease" -> record.neteaseThread()?.parentId
        "reddit" -> PlatformMetadataAdapters(record.extraMetadata, "reddit").reddit?.postId?.takeIf { it.isNotBlank() }
        "tieba" -> TiebaMetadata(record.extraMetadata).threadId.takeIf { it.isNotBlank() }?.let { "tieba_thread_$it" }
        else -> null
    }

    fun inferLegacyEngagement(platform: String, values: JsonObject): EngagementMetadata {
        fun count(vararg keys: String): Long? = keys.firstNotNullOfOrNull { values.optionalEngagementCount(it) }
        return when (platform) {
            "zhihu" -> EngagementMetadata(
                likeCount = count("voteup_count"), commentLikeCount = count("like_count"),
                replyCount = count("comment_count"), commentReplyCount = count("child_comment_count"),
                dislikeCount = count("dislike_count"), favoriteCount = count("favlists_count")
            )
            "douban" -> EngagementMetadata(
                likeCount = count("like_count", "voteup_count", "vote_count", "useful_count"),
                replyCount = count("comment_count"),
                repostCount = count("reshares_count", "retweet_count"),
                favoriteCount = count("favlists_count")
            )
            "tieba" -> EngagementMetadata(
                likeCount = count("agree_count"), replyCount = count("reply_count"),
                favoriteCount = count("favlists_count")
            )
            "twitter" -> EngagementMetadata(
                likeCount = count("like_count", "likeCount"),
                replyCount = count("reply_count", "comment_count", "commentCount"),
                repostCount = count("retweet_count", "repost_count", "repostCount"),
                bookmarkCount = count("bookmark_count", "bookmarkCount"),
                viewCount = count("views_count", "viewCount")
            )
            "weibo" -> EngagementMetadata(
                likeCount = count("like_count", "likeCount"),
                replyCount = count("comment_count", "commentCount"),
                repostCount = count("retweet_count", "repost_count", "repostCount"),
                viewCount = count("views_count", "viewCount")
            )
            "threads" -> EngagementMetadata(
                likeCount = count("like_count", "likeCount"),
                replyCount = count("reply_count", "comment_count", "commentCount"),
                repostCount = count("repost_count", "repostCount"),
                quoteCount = count("quote_count"),
                shareCount = count("reshare_count"),
                viewCount = count("view_count", "views_count", "viewCount")
            )
            "coolapk" -> EngagementMetadata(
                likeCount = count("likenum", "like_count"),
                replyCount = count("replynum", "comment_count"),
                favoriteCount = count("favnum", "favlists_count"),
                shareCount = count("share_num", "share_count")
            )
            "hupu" -> EngagementMetadata(
                likeCount = count("lights", "light_count"),
                replyCount = count("replies", "reply_count")
            )
            "xiaoheihe" -> EngagementMetadata(
                likeCount = count("link_award_num", "like_count", "up"),
                replyCount = count("comment_num", "reply_count", "child_num"),
                favoriteCount = count("favour_count", "favlists_count")
            )
            "bluesky" -> EngagementMetadata(
                likeCount = count("like_count", "likeCount"),
                replyCount = count("reply_count", "replyCount"),
                repostCount = count("repost_count", "repostCount"),
                quoteCount = count("quote_count", "quoteCount"),
                bookmarkCount = count("bookmark_count", "bookmarkCount")
            )
            "bilibili", "netease" -> EngagementMetadata(
                likeCount = count("like"), replyCount = count("reply"), viewCount = count("view"),
                favoriteCount = count("favorite"), shareCount = count("share")
            )
            "nga" -> EngagementMetadata(
                likeCount = count("vote_good"),
                replyCount = count("replies")
            )
            else -> EngagementMetadata()
        }
    }

    fun resolveLegacyCollectionMetadata(record: RecordContent, @Suppress("UNUSED_PARAMETER") raw: JsonObject): CollectionDetailMetadata {
        val detail = if (record is com.melonhu.indexrecord.data.model.DetailRecord) record else record.toEntity().toDetailRecord()
        val d = DoubanSubjectMetadata(detail)
        val rows = buildList {
            fun addRow(label: String, value: String) {
                if (value.isNotBlank()) add(CollectionInfoRow(label, value))
            }
            if (d.directors.isNotEmpty()) addRow("导演", d.directors.joinToString(" / "))
            if (d.actors.isNotEmpty()) addRow("主演", d.actors.take(8).joinToString(" / "))
            if (d.writers.isNotEmpty()) addRow("编剧", d.writers.take(4).joinToString(" / "))
            if (d.countries.isNotEmpty()) addRow("制片地区", d.countries.joinToString(" / "))
            if (d.languages.isNotEmpty()) addRow("语言", d.languages.joinToString(" / "))
            if (d.pubdate.isNotEmpty()) addRow("上映/首播", d.pubdate.joinToString(" / "))
            if (d.durations.isNotEmpty()) addRow("片长", d.durations.joinToString(" / "))
            if (d.episodesCount > 0) addRow("集数", "${d.episodesCount}集")
            if (d.author.isNotEmpty()) addRow("作者", d.author.joinToString(" / "))
            if (d.translator.isNotEmpty()) addRow("译者", d.translator.joinToString(" / "))
            if (d.press.isNotEmpty()) addRow("出版社", d.press.joinToString(" / "))
            if (d.pages.isNotEmpty()) addRow("页数", d.pages.joinToString(" / ") + "页")
            if (d.price.isNotEmpty()) addRow("定价", d.price.joinToString(" / "))
            if (d.binding.isNotBlank()) addRow("装帧", d.binding)
            if (d.isbn13.isNotBlank()) addRow("ISBN", d.isbn13)
            if (d.developers.isNotEmpty()) addRow("开发商", d.developers.joinToString(" / "))
            if (d.publishers.isNotEmpty()) addRow("发行商", d.publishers.joinToString(" / "))
            if (d.platforms.isNotEmpty()) addRow("平台", d.platforms.joinToString(" / "))
            if (d.releaseDate.isNotBlank()) addRow("发售日期", d.releaseDate)
            if (d.singer.isNotEmpty()) addRow("表演者", d.singer.joinToString(" / "))
            if (d.discs.isNotEmpty()) addRow("唱片数", d.discs.joinToString(" / "))
        }
        val isDouban = record.platform == "douban"
        return CollectionDetailMetadata(
            title = d.subjectTitle,
            originalTitle = d.originalTitle,
            subtypeLabel = d.subtypeLabel,
            year = d.year,
            subtitle = d.cardSubtitle,
            coverUrl = d.coverUrl,
            accentColor = d.headerBackgroundColor,
            intro = d.intro,
            ratingLabel = if (isDouban) "豆瓣评分" else "评分",
            ratingBadge = if (isDouban) "TM" else "",
            ratingValue = d.ratingVal,
            ratingStars = d.ratingStars,
            ratingCount = d.ratingCount,
            honors = d.honors,
            genres = d.genres,
            infoRows = rows
        )
    }

    fun resolveLegacyQaMetadata(record: RecordContent, meta: JsonObject): QaCollectionMetadata {
        fun JsonObject.str(key: String): String =
            runCatching { get(key)?.takeUnless { it.isJsonNull }?.asString.orEmpty() }.getOrDefault("")
        fun JsonObject.lng(key: String): Long =
            runCatching { get(key)?.asLong ?: 0L }.getOrDefault(0L)
        fun objects(key: String): List<JsonObject> = runCatching {
            meta.getAsJsonArray(key)?.filter { it.isJsonObject }?.map { it.asJsonObject }.orEmpty()
        }.getOrDefault(emptyList())

        val topics = objects("topics").mapNotNull {
            val id = it.str("id")
            val name = it.str("name")
            if (id.isBlank() || name.isBlank()) null else QaTopicRef(id, name)
        }
        val answerPrefix = if (record.platform == "zhihu") "zhihu_answer_" else "${record.platform}_answer_"
        val defaultAuthor = if (record.platform == "zhihu") "知乎用户" else "匿名用户"
        val refs = objects("answer_refs").mapNotNull {
            val id = it.str("id")
            if (id.isBlank()) return@mapNotNull null
            val author = runCatching { it.getAsJsonObject("author") }.getOrNull()
            val targetId = if (id.startsWith("${record.platform}_")) id else "$answerPrefix$id"
            QaAnswerRef(
                id = id,
                excerpt = it.str("excerpt"),
                createdTimeSec = it.lng("created_time"),
                updatedTimeSec = it.lng("updated_time"),
                voteupCount = it.lng("voteup_count"),
                commentCount = it.lng("comment_count"),
                authorId = author?.str("id").orEmpty(),
                authorName = author?.str("name")?.takeIf { n -> n.isNotBlank() } ?: defaultAuthor,
                authorAvatar = author?.str("avatar_url").orEmpty(),
                excerptFormat = RecordBodyFormat.HTML,
                targetPlatformId = targetId
            )
        }.distinctBy { it.id }

        return QaCollectionMetadata(
            excerpt = meta.str("excerpt"),
            topics = topics,
            answerRefs = refs
        )
    }

    fun resolveLegacyForumMetadata(record: RecordContent, @Suppress("UNUSED_PARAMETER") raw: JsonObject): ForumRecordMetadata {
        val t = TiebaMetadata(record.extraMetadata)
        return ForumRecordMetadata(
            forumName = t.forumName,
            forumSuffix = if (record.platform == "tieba" && t.forumName.isNotBlank()) "吧" else "",
            threadTitle = t.threadTitle,
            floorNumber = t.floorNumber,
            subFloorNumber = t.subFloorNumber,
            replyToName = t.replyToName,
            replyToId = t.replyToId,
            replyCount = t.replyCount
        )
    }

    fun resolveLegacyReferenceTarget(record: RecordContent): UniversalRecord? {
        val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform).douban ?: return null
        if (metadata.subjectId.isBlank() || metadata.subjectTitle.isBlank()) return null
        return UniversalRecord(
            platform = record.platform,
            recordType = "subject",
            sourceApp = record.sourceApp,
            platformId = record.parentId,
            title = metadata.subjectTitle,
            content = metadata.subjectTitle,
            extraMetadata = record.extraMetadata
        )
    }

    fun resolveLegacyRelatedTabs(platform: String): List<RelatedFilterTabDescriptor> = when (platform) {
        "douban" -> listOf(
            RelatedFilterTabDescriptor("interest", "短评"),
            RelatedFilterTabDescriptor("review", "长评"),
            RelatedFilterTabDescriptor("topic", "讨论")
        )
        else -> emptyList()
    }

    fun resolveLegacyHomeGroupKind(platform: String, recordType: String): String = when {
        platform == "zhihu" && recordType == "answer" -> "ANSWERS"
        platform == "douban" && recordType == "interest" -> "COLLECTION_ITEMS"
        else -> ""
    }

    data class LegacyPlatformColors(
        val brand: Long,
        val lightContainer: Long,
        val lightText: Long,
        val darkContainer: Long,
        val darkText: Long
    )

    private const val LEGACY_DOUBAN_USER_AGENT =
        "api-client/1 com.douban.frodo/7.132.0(360) Android/34 platform/mobile"
    private const val LEGACY_COOLAPK_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/130.0.6723.107 Mobile Safari/537.36 #CoolMarket#14.5.3"

    fun resolveLegacyBadgeColors(platform: String): Pair<Long, Long>? = when (platform.lowercase()) {
        "twitter", "x", "com.twitter.android" -> 0xFF000000L to 0xFFFFFFFFL
        else -> null
    }

    fun resolveLegacyThemeColors(platform: String): LegacyPlatformColors? = when (platform.lowercase()) {
        "zhihu", "com.zhihu.android", "com.github.zly2006.zhplus", "com.github.zly2006.zhplus.lite",
        "bluesky", "xyz.blueskyweb.app" -> LegacyPlatformColors(
            brand = 0xFF0084FFL,
            lightContainer = 0xFFE8F3FFL,
            lightText = 0xFF0066CCL,
            darkContainer = 0xFF102842L,
            darkText = 0xFF70B8FFL
        )
        "douban", "com.douban.frodo" -> LegacyPlatformColors(
            brand = 0xFF2E963DL,
            lightContainer = 0xFFE8F5E9L,
            lightText = 0xFF1B5E20L,
            darkContainer = 0xFF14301BL,
            darkText = 0xFF74C682L
        )
        "tieba", "com.baidu.tieba", "com.huanchengfly.tieba.post" -> LegacyPlatformColors(
            brand = 0xFF4E6EF2L,
            lightContainer = 0xFFEDF1FFL,
            lightText = 0xFF3050D6L,
            darkContainer = 0xFF15224DL,
            darkText = 0xFF8AA3FFL
        )
        "weibo", "com.sina.weibo", "com.weico.international" -> LegacyPlatformColors(
            brand = 0xFFE96B10L,
            lightContainer = 0xFFFFF0E3L,
            lightText = 0xFF963E00L,
            darkContainer = 0xFF3B2314L,
            darkText = 0xFFFFB77AL
        )
        "twitter", "x", "com.twitter.android", "threads", "com.instagram.barcelona" -> LegacyPlatformColors(
            brand = 0xFF000000L,
            lightContainer = 0xFFF0F0F0L,
            lightText = 0xFF0F1419L,
            darkContainer = 0xFF242628L,
            darkText = 0xFFE7E9EAL
        )
        "reddit", "com.reddit.frontpage" -> LegacyPlatformColors(
            brand = 0xFFFF4500L,
            lightContainer = 0xFFFFEDE5L,
            lightText = 0xFFA92E00L,
            darkContainer = 0xFF3C1D12L,
            darkText = 0xFFFFAB87L
        )
        "coolapk", "com.coolapk.market" -> LegacyPlatformColors(
            brand = 0xFF0FB066L,
            lightContainer = 0xFFE8F8F0L,
            lightText = 0xFF0A6E3FL,
            darkContainer = 0xFF143826L,
            darkText = 0xFF7AE0AAL
        )
        "hupu", "com.hupu.games" -> LegacyPlatformColors(
            brand = 0xFFC60100L,
            lightContainer = 0xFFFFEBEEL,
            lightText = 0xFFB71C1CL,
            darkContainer = 0xFF3A1012L,
            darkText = 0xFFFF8A85L
        )
        "xiaoheihe", "com.max.xiaoheihe" -> LegacyPlatformColors(
            brand = 0xFF383C3FL,
            lightContainer = 0xFFEBECEEL,
            lightText = 0xFF202326L,
            darkContainer = 0xFF232628L,
            darkText = 0xFFDCDFE2L
        )
        "nga", "gov.pianzong.androidnga" -> LegacyPlatformColors(
            brand = 0xFFB4691EL,
            lightContainer = 0xFFFFF3E0L,
            lightText = 0xFF7A440FL,
            darkContainer = 0xFF3B2611L,
            darkText = 0xFFFFCA8AL
        )
        "bilibili", "tv.danmaku.bili", "com.bilibili.app.in", "com.example.piliplus" -> LegacyPlatformColors(
            brand = 0xFFFB7299L,
            lightContainer = 0xFFFFEDF3L,
            lightText = 0xFF97284DL,
            darkContainer = 0xFF3B1D29L,
            darkText = 0xFFFF9FBBL
        )
        "netease", "com.netease.cloudmusic" -> LegacyPlatformColors(
            brand = 0xFFEC4141L,
            lightContainer = 0xFFFFECECL,
            lightText = 0xFFA81D1DL,
            darkContainer = 0xFF3E1818L,
            darkText = 0xFFFF9B9BL
        )
        else -> null
    }

    /** Upgrades legacy HTTP CDN image URLs (for archived rows without active plugin rules) to HTTPS. */
    fun upgradeLegacyImageUrl(url: HttpUrl): HttpUrl {
        val host = url.host
        return if (!url.isHttps && url.port == 80 &&
            (host.endsWith(".hdslb.com") || host.endsWith(".music.126.net"))
        ) {
            url.newBuilder().scheme("https").port(443).build()
        } else {
            url
        }
    }

    /** Provides fallback anti-hotlink headers for archived rows whose plugin is not installed. */
    fun resolveLegacyImageHeaders(url: HttpUrl): Map<String, String> {
        val urlText = url.toString()
        val host = url.host
        return when {
            urlText.contains("doubanio.com") || urlText.contains("douban.com") -> mapOf(
                "User-Agent" to LEGACY_DOUBAN_USER_AGENT,
                "Referer" to "https://frodo.douban.com/"
            )
            urlText.contains("coolapk.com") -> mapOf(
                "User-Agent" to LEGACY_COOLAPK_USER_AGENT
            )
            urlText.contains("zhimg.com") || urlText.contains("zhihu.com") -> mapOf(
                "Referer" to "https://www.zhihu.com/"
            )
            host == "sinaimg.cn" || host.endsWith(".sinaimg.cn") -> mapOf(
                "Referer" to "https://weibo.com/"
            )
            else -> emptyMap()
        }
    }
}
