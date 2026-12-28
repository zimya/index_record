package com.melonhu.indexrecord.data.model

import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index
import io.objectbox.annotation.Unique

@Entity
data class RawData(
    @Id var id: Long = 0,
    var url: String = "",
    var json: String = "",
    var hostApp: String = "",
    var timestamp: Long = System.currentTimeMillis(),
    // false = active pending/retryable raw data; true = dismissed by user (never auto-retried or shown again).
    var isParsed: Boolean = false,
    // Nullable for ObjectBox schema backward compatibility with existing rows.
    var pluginId: String? = null,
    var contentType: String? = null,
    var payloadEncoding: String? = null,
    var eventId: String? = null
)

@Entity
data class UniversalRecord(
    @Id override var id: Long = 0,

    // 1. 来源标识 (Routing)
    @Index override var platform: String = "",     // 平台： "zhihu", "douban", "twitter", "tieba"
    @Index override var recordType: String = "",   // 类型： "article", "answer", "comment", "tweet", "thread"（Threads 主帖）, "lou"（贴吧主帖）
    @Index override var sourceApp: String? = null,

    // 2. 唯一标识 (Deduplication) - 用于防止重复记录同一条内容
    @Unique override var platformId: String = "",  // 该内容在原平台的唯一ID（例如知乎回答的ID）

    // 3. 核心内容 (Core Content)
    override var title: String = "",               // 标题（推文、评论通常为空）
    override var content: String = "",             // 正文；由 contentFormat 明确解释

    // 4. 作者信息 (Author)
    @Index override var authorId: String = "",     // 作者在平台的ID
    override var authorName: String = "",          // 作者昵称
    override var authorAvatar: String = "",        // 作者头像URL

    // 5. 关系与溯源 (Relation)
    override var sourceUrl: String = "",           // 抓取来源链接
    @Index override var parentId: String = "",            // 关系目标的存储 ID；领域含义统一由 RecordRelations 解释

    // 6. 时间戳 (Time)
    override var publishTime: Long = 0,            // 内容在平台上的发布/更新时间
    @Index override var captureTime: Long = System.currentTimeMillis(), // 我们的抓取时间

    // 7. 扩展数据 (Extension) - JSON 格式
    override var extraMetadata: String = "{}",

    // Stable wire value, not an enum ordinal. The default body is literal plain text.
    override var contentFormat: String = RecordBodyFormat.PLAIN_TEXT.storageValue,

    // 8. 通用图谱索引字段（全部可空，保证 ObjectBox 历史数据零迁移兼容）
    @Index override var canonicalId: String? = null,
    @Index override var rootId: String? = null,
    override var relationKind: String? = null,

    // Local change cursor and portable content version. Existing rows read zero.
    @Index var changeId: Long = 0,
    var modifiedAt: Long = 0
) : RecordContent

/** Survives removal of the last record. Advanced in the same transaction as a full clear. */
@Entity
data class RecordStoreGeneration(
    @Id(assignable = true) var id: Long = 1L,
    var generation: Long = 0L
)

internal fun io.objectbox.BoxStore.recordStoreGeneration(): Long =
    callInReadTx { boxFor(RecordStoreGeneration::class.java).get(1L)?.generation ?: 0L }
