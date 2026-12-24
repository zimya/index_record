package com.melonhu.indexrecord.plugin

import androidx.annotation.Keep

object PluginProtocol {
    const val PROTOCOL_VERSION = 1
    const val MIN_SUPPORTED_PROTOCOL = 1
    const val MAX_SUPPORTED_PROTOCOL = 1

    const val ACTION_PLUGIN_SERVICE = "com.melonhu.indexrecord.action.PLUGIN_SERVICE"
    const val META_PROTOCOL_VERSION = "indexrecord.plugin.protocol_version"
    const val META_MANIFEST_ASSET = "indexrecord.plugin.manifest"
    const val DEFAULT_MANIFEST_ASSET = "plugin-manifest.json"

    const val CONTENT_TYPE_CANONICAL_PREFIX = "application/vnd.indexrecord.canonical+json"
    const val QUEUE_DIR = "index_record_queue"

    // IPC Bundle keys
    const val KEY_PROTOCOL_VERSION = "protocol_version"
    const val KEY_REQUEST_JSON = "request_json"
    const val KEY_RESPONSE_JSON = "response_json"
    const val KEY_RESPONSE_PFD = "response_pfd"
    const val KEY_PAYLOAD_PFDS = "payload_pfds"

    // Runtime status keys
    const val KEY_LSPOSED_ACTIVE = "lsposed_active"
    const val KEY_NATIVE_ACTIVE = "native_active"
    const val KEY_LSPOSED_FRAMEWORK = "lsposed_framework"
    const val KEY_LSPOSED_VERSION = "lsposed_version"
    const val KEY_ACTIVE_SCOPES = "active_scopes"

    const val MAX_INLINE_PAYLOAD_BYTES = 128 * 1024
    const val MAX_SINGLE_PAYLOAD_BYTES = 16 * 1024 * 1024
    const val PARSE_TIMEOUT_MS = 15_000L
    const val IDLE_UNBIND_MS = 15_000L
    const val CIRCUIT_BREAKER_THRESHOLD = 3

    const val LEGACY_OFFICIAL_REPO_URL =
        "https://indexrecord.melonhu.com/plugins/index.json"
    const val DEFAULT_OFFICIAL_REPO_URL =
        "https://github.com/nanguaguag/index_record_plugins_repo/releases/latest/download/index.json"

    val SAFE_PLUGIN_ID_REGEX = Regex("^[a-z][a-z0-9._-]{2,63}$")
    val SAFE_PLATFORM_ID_REGEX = Regex("^[a-z][a-z0-9_]{1,31}$")
    val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    val BLOCKED_TARGET_PACKAGES = setOf(
        "android",
        "system",
        "com.android.systemui",
        "com.android.settings",
        "com.google.android.gms",
        "com.melonhu.indexrecord",
        "com.topjohnwu.magisk",
        "me.weishu.kernelsu",
        "me.bmax.apatch"
    )

    val BLOCKED_TARGET_PREFIXES = listOf(
        "com.android.providers."
    )

    val ALLOWED_IMAGE_HEADER_KEYS = setOf("Referer", "User-Agent", "Accept")

    fun isBlockedTargetPackage(pkg: String): Boolean {
        if (pkg in BLOCKED_TARGET_PACKAGES) return true
        return BLOCKED_TARGET_PREFIXES.any { pkg.startsWith(it) }
    }

    fun isCanonicalContentType(contentType: String?): Boolean =
        contentType?.trim()?.startsWith(CONTENT_TYPE_CANONICAL_PREFIX, ignoreCase = true) == true
}

enum class PipelineMode {
    RAW_AND_PARSER,
    CANONICAL_DIRECT,
    HYBRID;

    companion object {
        fun fromWire(value: String?): PipelineMode =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: RAW_AND_PARSER
    }
}

enum class IntegrationMode {
    XPOSED_MODULE,
    NATIVE_HOST_APP;

    companion object {
        fun fromWire(value: String?): IntegrationMode =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: XPOSED_MODULE
    }
}

enum class RecordRole {
    PRIMARY,
    SECONDARY;

    companion object {
        fun fromWire(value: String?): RecordRole =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: SECONDARY
    }
}

enum class LayoutTemplate {
    STANDARD,
    QA_QUESTION,
    SUBJECT_COLLECTION,
    FORUM_THREAD;

    companion object {
        fun fromWire(value: String?): LayoutTemplate = when (value?.trim()?.lowercase()) {
            "qa_question" -> QA_QUESTION
            "subject_collection" -> SUBJECT_COLLECTION
            "forum_thread" -> FORUM_THREAD
            else -> STANDARD
        }
    }
}

enum class PluginTrustLevel {
    OFFICIAL,
    VERIFIED,
    LOCAL
}

enum class PluginHealthState {
    ACTIVE,
    UNKNOWN_UNREACHABLE,
    INACTIVE_LSPOSED,
    INACTIVE_NATIVE,
    DISABLED,
    PENDING_TRUST,
    CIRCUIT_OPEN,
    INCOMPATIBLE
}

@Keep
data class PluginCapabilities(
    val integrationMode: String = IntegrationMode.XPOSED_MODULE.name,
    val pipelineMode: String = PipelineMode.RAW_AND_PARSER.name,
    val rootPullSupported: Boolean = true,
    val requiresNativeHook: Boolean = false,
    val supportsDiagnostics: Boolean = true
) {
    val resolvedIntegrationMode: IntegrationMode get() = IntegrationMode.fromWire(integrationMode)
    val resolvedPipelineMode: PipelineMode get() = PipelineMode.fromWire(pipelineMode)
}

@Keep
data class TargetPackageDescriptor(
    val packageName: String = "",
    val label: String = "",
    val minVersionCode: Long = 0L
)

@Keep
data class RecordTypeDescriptor(
    val type: String = "",
    val label: String = "",
    val labelI18n: Map<String, String> = emptyMap(),
    val role: String = RecordRole.SECONDARY.name,
    val supportsLocalReplies: Boolean = true,
    val layoutTemplate: String = "standard",
    val homeGroupKind: String = ""
) {
    val resolvedRole: RecordRole get() = RecordRole.fromWire(role)
    val resolvedLayout: LayoutTemplate get() = LayoutTemplate.fromWire(layoutTemplate)
}

@Keep
data class RelatedFilterTabDescriptor(
    val recordType: String = "",
    val label: String = ""
)

@Keep
data class ImageRuleDescriptor(
    val hostSuffix: String = "",
    val upgradeHttps: Boolean = false,
    val headers: Map<String, String> = emptyMap()
)

@Keep
data class PlatformDescriptor(
    val platformId: String = "",
    val displayName: String = "",
    val displayNameI18n: Map<String, String> = emptyMap(),
    val brandColor: String = "",
    val badgeBgColor: String = "",
    val badgeTextColor: String = "",
    val defaultPackage: String = "",
    val targetPackages: List<TargetPackageDescriptor> = emptyList(),
    val recordTypes: List<RecordTypeDescriptor> = emptyList(),
    val relatedFilterTabs: List<RelatedFilterTabDescriptor> = emptyList(),
    val imageRules: List<ImageRuleDescriptor> = emptyList(),
    val deepLinkSchemes: List<String> = listOf("https", "http")
)

@Keep
data class PluginSettingOption(
    val value: String = "",
    val label: String = ""
)

@Keep
data class PluginSettingDescriptor(
    val key: String = "",
    val type: String = "ENUM",
    val title: String = "",
    val titleI18n: Map<String, String> = emptyMap(),
    val description: String = "",
    val defaultValue: String = "",
    val options: List<PluginSettingOption> = emptyList()
)

@Keep
data class PluginManifest(
    val schemaVersion: Int = 1,
    val pluginId: String = "",
    val name: String = "",
    val nameI18n: Map<String, String> = emptyMap(),
    val description: String = "",
    val author: String = "",
    val homepage: String = "",
    val minHostVersionCode: Int = 1,
    val protocolVersion: Int = PluginProtocol.PROTOCOL_VERSION,
    val capabilities: PluginCapabilities = PluginCapabilities(),
    val platforms: List<PlatformDescriptor> = emptyList(),
    val settings: List<PluginSettingDescriptor> = emptyList()
) {
    fun allTargetPackages(): List<String> =
        platforms.flatMap { p -> p.targetPackages.map { it.packageName } }.distinct()
}

enum class RuntimeStatusSource {
    UNREACHABLE,
    LIVE_LSPOSED,
    NATIVE_INTEGRATION,
    HOOK_HEARTBEAT
}

data class PluginRuntimeStatus(
    val lsposedActive: Boolean = false,
    val nativeIntegrated: Boolean = false,
    val frameworkName: String = "",
    val frameworkVersion: String? = null,
    val activeScopes: Set<String> = emptySet(),
    val reachable: Boolean = false,
    val statusSource: RuntimeStatusSource = RuntimeStatusSource.UNREACHABLE
) {
    val isActive: Boolean
        get() = lsposedActive || nativeIntegrated
}

data class InstalledPlugin(
    val pluginId: String,
    val packageName: String,
    val serviceClassName: String,
    val versionName: String,
    val versionCode: Long,
    val signingCertSha256: String,
    val trustLevel: PluginTrustLevel,
    val manifest: PluginManifest,
    val declaredPermissions: List<String>,
    val hasInternetPermission: Boolean,
    val sensitivePermissions: List<String> = emptyList(),
    val enabled: Boolean,
    val rootPullAuthorized: Boolean,
    val trustConfirmed: Boolean,
    val protocolCompatible: Boolean,
    val circuitOpen: Boolean,
    val consecutiveFailures: Int,
    val lastError: String?,
    val runtimeStatus: PluginRuntimeStatus = PluginRuntimeStatus()
) {
    val isNativeHostApp: Boolean
        get() = manifest.capabilities.resolvedIntegrationMode == IntegrationMode.NATIVE_HOST_APP

    val healthState: PluginHealthState
        get() = when {
            !protocolCompatible -> PluginHealthState.INCOMPATIBLE
            !enabled -> PluginHealthState.DISABLED
            !trustConfirmed -> PluginHealthState.PENDING_TRUST
            circuitOpen -> PluginHealthState.CIRCUIT_OPEN
            isNativeHostApp -> if (runtimeStatus.nativeIntegrated) PluginHealthState.ACTIVE else PluginHealthState.INACTIVE_NATIVE
            !runtimeStatus.reachable -> PluginHealthState.UNKNOWN_UNREACHABLE
            !runtimeStatus.lsposedActive -> PluginHealthState.INACTIVE_LSPOSED
            else -> PluginHealthState.ACTIVE
        }
}

// --- IPC Parsing DTOs ---

@Keep
data class PluginRawItemDto(
    val rawId: Long = 0L,
    val url: String = "",
    val cleanUrl: String = "",
    val hostApp: String = "",
    val contentType: String = "",
    val timestamp: Long = 0L,
    val inlinePayloadBase64: String? = null,
    val pfdKey: String? = null
)

@Keep
data class PluginParseBatchRequestDto(
    val protocolVersion: Int = PluginProtocol.PROTOCOL_VERSION,
    val pluginId: String = "",
    val settings: Map<String, String> = emptyMap(),
    val items: List<PluginRawItemDto> = emptyList()
)

@Keep
data class InfoRowDto(
    val label: String = "",
    val value: String = ""
)

@Keep
data class SubjectCollectionMetaDto(
    val title: String = "",
    val originalTitle: String = "",
    val subtypeLabel: String = "",
    val year: String = "",
    val subtitle: String = "",
    val coverUrl: String = "",
    val accentColor: String = "",
    val intro: String = "",
    val ratingLabel: String = "",
    val ratingBadge: String = "",
    val ratingValue: Double = 0.0,
    val ratingStars: Double = 0.0,
    val ratingCount: Long = 0L,
    val honors: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val infoRows: List<InfoRowDto> = emptyList()
)

@Keep
data class QaTopicRefDto(
    val id: String = "",
    val name: String = ""
)

@Keep
data class QaAnswerRefDto(
    val id: String = "",
    val targetPlatformId: String = "",
    val excerpt: String = "",
    val createdTimeSec: Long = 0L,
    val updatedTimeSec: Long = 0L,
    val voteupCount: Long = 0L,
    val commentCount: Long = 0L,
    val authorId: String = "",
    val authorName: String = "",
    val authorAvatar: String = "",
    val excerptFormat: String = "html"
)

@Keep
data class QaCollectionMetaDto(
    val excerpt: String = "",
    val topics: List<QaTopicRefDto> = emptyList(),
    val answerRefs: List<QaAnswerRefDto> = emptyList()
)

@Keep
data class ReferenceTargetDto(
    val recordType: String = "",
    val platformId: String = "",
    val title: String = "",
    val subtitle: String = ""
)

@Keep
data class StandardMetadataDto(
    val likeCount: Long? = null,
    val commentLikeCount: Long? = null,
    val dislikeCount: Long? = null,
    val replyCount: Long? = null,
    val commentReplyCount: Long? = null,
    val repostCount: Long? = null,
    val quoteCount: Long? = null,
    val shareCount: Long? = null,
    val bookmarkCount: Long? = null,
    val favoriteCount: Long? = null,
    val viewCount: Long? = null,
    val danmakuCount: Long? = null,
    val coinCount: Long? = null,
    val batteryCount: Long? = null,
    val score: Long? = null,
    val useScoreMetric: Boolean? = null,
    val commentsHasNextPage: Boolean? = null,
    val ipLocation: String? = null,
    val coverUrl: String? = null,
    val images: List<String>? = null,
    val durationSec: Long? = null,
    val likeLabel: String? = null,
    val replyLabel: String? = null,
    val extraBadges: List<String>? = null,
    val authorHeadline: String? = null,
    val starRating: Double? = null,
    val contextLabel: String? = null,
    val previewText: String? = null,
    val previewFormat: String? = null,
    val forumName: String? = null,
    val forumSuffix: String? = null,
    val floorNumber: Long? = null,
    val subFloorNumber: Long? = null,
    val threadTitle: String? = null,
    val replyToName: String? = null,
    val replyToId: String? = null,
    val groupTitle: String? = null,
    val groupTypeLabel: String? = null,
    val subject: SubjectCollectionMetaDto? = null,
    val qa: QaCollectionMetaDto? = null,
    val refTarget: ReferenceTargetDto? = null
)

@Keep
data class PluginRecordDto(
    val platform: String = "",
    val recordType: String = "",
    val sourceApp: String? = null,
    val platformId: String = "",
    val canonicalId: String? = null,
    val title: String = "",
    val content: String = "",
    val contentFormat: String = "plain_text",
    val authorId: String = "",
    val authorName: String = "",
    val authorAvatar: String = "",
    val sourceUrl: String = "",
    val parentId: String = "",
    val rootId: String = "",
    val relationKind: String = "NONE",
    val publishTime: Long = 0L,
    val captureTime: Long = 0L,
    val readVisitKey: String? = null,
    val upsertOnly: Boolean = false,
    val mergePolicy: String = "DEFAULT",
    val bodyComplete: Boolean? = null,
    val visitMode: String = "IMMEDIATE",
    val extraMetadataJson: String? = null,
    val stdMetadata: StandardMetadataDto? = null
)

@Keep
data class PluginRecordPatchDto(
    val platform: String = "",
    val platformId: String = "",
    val matchParentId: String = "",
    val matchRecordType: String = "",
    val matchExtraKey: String = "",
    val matchExtraValue: String = "",
    val fillMissingTitle: String? = null,
    val setTitle: String? = null,
    val fillMissingParentId: String? = null,
    val setParentId: String? = null,
    val mergeExtraJson: String? = null
)

@Keep
data class PluginReadVisitDto(
    val platform: String = "",
    val postId: String = "",
    val token: String? = null,
    val captureTime: Long = 0L
)

@Keep
data class PluginDiagnosticDto(
    val stage: String = "",
    val message: String = ""
)

@Keep
data class PluginItemResultDto(
    val rawId: Long = 0L,
    val status: String = "SUCCESS", // SUCCESS, PARTIAL, IGNORED, FAILURE
    val reason: String? = null,
    val diagnostics: List<PluginDiagnosticDto> = emptyList(),
    val records: List<PluginRecordDto> = emptyList(),
    val patches: List<PluginRecordPatchDto> = emptyList(),
    val readVisits: List<PluginReadVisitDto> = emptyList()
)

@Keep
data class PluginParseBatchResponseDto(
    val protocolVersion: Int = PluginProtocol.PROTOCOL_VERSION,
    val results: List<PluginItemResultDto> = emptyList()
)

// --- Plugin Repository Index DTOs ---

@Keep
data class RemotePluginApk(
    val abi: String = "universal",
    val downloadUrl: String = "",
    val sha256: String = "",
    val sizeBytes: Long = 0L
)

@Keep
data class RemotePluginVersion(
    val versionName: String = "",
    val versionCode: Long = 0L,
    val releasedAt: Long = 0L,
    val changelog: String = "",
    val signingCertSha256: String = "",
    val apks: List<RemotePluginApk> = emptyList()
)

@Keep
data class RemotePluginEntry(
    val pluginId: String = "",
    val name: String = "",
    val nameI18n: Map<String, String> = emptyMap(),
    val summary: String = "",
    val author: String = "",
    val trustLevel: String = "COMMUNITY",
    val iconUrl: String = "",
    val homepageUrl: String = "",
    val platforms: List<String> = emptyList(),
    val targetPackages: List<String> = emptyList(),
    val protocolVersion: Int = 1,
    val minHostVersionCode: Int = 1,
    val latestVersion: RemotePluginVersion = RemotePluginVersion()
)

@Keep
data class PluginRepoIndex(
    val repoSchemaVersion: Int = 1,
    val repoId: String = "",
    val repoName: String = "",
    val repoDescription: String = "",
    val updatedAt: Long = 0L,
    val plugins: List<RemotePluginEntry> = emptyList()
)

@Keep
data class PluginRepoSource(
    val id: String = "",
    val name: String = "",
    val url: String = "",
    val official: Boolean = false,
    val enabled: Boolean = true
)
