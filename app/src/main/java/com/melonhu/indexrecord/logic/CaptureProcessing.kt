package com.melonhu.indexrecord.logic

import android.content.Context
import com.google.gson.Gson
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginItemResultDto
import com.melonhu.indexrecord.plugin.PluginManifest
import com.melonhu.indexrecord.plugin.PluginParserClient
import com.melonhu.indexrecord.plugin.PluginPreferencesStore
import com.melonhu.indexrecord.plugin.PluginProtocol
import com.melonhu.indexrecord.plugin.PluginRawItemDto
import com.melonhu.indexrecord.plugin.PluginRecordPatchDto
import com.melonhu.indexrecord.sync.RawPayloadCodec
import kotlinx.coroutines.runBlocking

internal data class ParsedCapture(
    val rawId: Long,
    val records: List<UniversalRecord>,
    val isCompleted: Boolean = false,
    val result: ParseResult = ParseResult.Success(records),
    val parsedRecords: List<UniversalRecord> = records.map { it.copy() },
    val patches: List<PluginRecordPatchDto> = emptyList(),
    val readVisits: List<DeferredReadVisit> = emptyList(),
    val upsertOnlyFlags: Map<Int, Boolean> = emptyMap(),
    val readVisitKeys: Map<Int, String> = emptyMap(),
    val eventId: String? = null
)

internal fun rawSnapshotKey(
    rawId: Long, record: UniversalRecord, occurrence: Int,
    eventId: String? = null
): String {
    // Pre-upgrade pending raws have no UUID. Keep their old key on every retry,
    // even when the plugin supplies a different timestamp or record order.
    val prefix = if (eventId == null) "raw:$rawId" else "raw2:$eventId"
    return "$prefix:${record.platform.length}:${record.platform}:${record.platformId}:$occurrence"
}

/**
 * Coordinates plugin-based parsing (both Canonical Direct Emit and batched AIDL IPluginParserService)
 * and transactional persistence into ObjectBox.
 */
internal class CaptureProcessing(
    private val contextProvider: () -> Context?,
    private val batchParser: suspend (
        plugin: InstalledPlugin,
        items: List<Pair<PluginRawItemDto, ByteArray>>,
        settings: Map<String, String>
    ) -> Result<List<PluginItemResultDto>> = { plugin, items, settings ->
        val ctx = contextProvider()
        if (ctx == null) {
            Result.failure(IllegalStateException("Application context unavailable"))
        } else {
            PluginParserClient.parseBatch(ctx, plugin, items, settings).map { it.results }
        }
    }
) {
    private val gson = Gson()

    fun parseChunk(
        chunk: List<RawData>,
        persistence: RecordPersistence,
        onError: (RawData, Exception) -> Unit
    ): List<ParsedCapture> {
        val byRawId = LinkedHashMap<Long, ParsedCapture>(chunk.size)
        val pendingByPlugin = LinkedHashMap<InstalledPlugin, MutableList<RawData>>()

        for (raw in chunk) {
            val plugin = resolvePlugin(raw)
            if (PluginProtocol.isCanonicalContentType(raw.contentType) &&
                (raw.pluginId.isNullOrBlank() || plugin != null)
            ) {
                val capture = parseCanonical(raw, plugin?.manifest)
                byRawId[raw.id] = complete(capture, persistence)
                continue
            }

            if (plugin == null) {
                // Keep raw data if plugin is temporarily disabled/uninstalled or unknown?
                // Retain if pluginId is set (plugin might be disabled/uninstalled temporarily); ignore only if truly unroutable.
                byRawId[raw.id] = ParsedCapture(
                    rawId = raw.id,
                    records = emptyList(),
                    isCompleted = true,
                    result = if (!raw.pluginId.isNullOrBlank()) {
                        ParseResult.Failure(listOf(ParseDiagnostic("plugin.route", "Plugin '${raw.pluginId}' is not active")))
                    } else {
                        ParseResult.Ignored("No active plugin handles hostApp '${raw.hostApp}'")
                    }
                )
                continue
            }
            if (plugin.circuitOpen) {
                byRawId[raw.id] = ParsedCapture(
                    rawId = raw.id,
                    records = emptyList(),
                    isCompleted = true,
                    result = ParseResult.Failure(listOf(ParseDiagnostic("plugin.circuit", "Plugin '${plugin.pluginId}' circuit open")))
                )
                continue
            }
            pendingByPlugin.getOrPut(plugin) { mutableListOf() }.add(raw)
        }

        for ((plugin, raws) in pendingByPlugin) {
            val settings = PluginPreferencesStore.getPluginSettings(plugin.pluginId, plugin.manifest)
            val wireItems = raws.map { raw ->
                val cleanUrl = raw.url.substringBefore("?")
                val dto = PluginRawItemDto(
                    rawId = raw.id,
                    url = raw.url,
                    cleanUrl = cleanUrl,
                    hostApp = raw.hostApp,
                    contentType = raw.contentType.orEmpty(),
                    timestamp = raw.timestamp
                )
                dto to RawPayloadCodec.decode(raw)
            }
            val batchResult = runBlocking { batchParser(plugin, wireItems, settings) }
            // A malformed response for one raw must not choose an arbitrary duplicate
            // or prevent the remainder of the batch from being persisted.
            val resultById = batchResult.getOrNull()?.filterNotNull()?.groupBy { it.rawId }.orEmpty()
            val batchFailure = batchResult.exceptionOrNull()

            for (raw in raws) {
                if (batchFailure != null) {
                    val ex = (batchFailure as? Exception) ?: RuntimeException(batchFailure)
                    onError(raw, ex)
                    byRawId[raw.id] = ParsedCapture(
                        rawId = raw.id,
                        records = emptyList(),
                        isCompleted = true,
                        result = ParseResult.failure("plugin.ipc", ex)
                    )
                    continue
                }
                val itemDto = resultById[raw.id]?.singleOrNull()
                if (itemDto == null) {
                    byRawId[raw.id] = ParsedCapture(
                        rawId = raw.id,
                        records = emptyList(),
                        isCompleted = true,
                        result = ParseResult.Failure(listOf(ParseDiagnostic("plugin.ipc", "Missing or duplicate result for rawId=${raw.id}")))
                    )
                    continue
                }
                val capture = runCatching { decodeItemResult(raw.id, itemDto, plugin.manifest) }.getOrElse { err ->
                    val ex = (err as? Exception) ?: RuntimeException(err)
                    onError(raw, ex)
                    ParsedCapture(
                        rawId = raw.id,
                        records = emptyList(),
                        isCompleted = true,
                        result = ParseResult.failure("plugin.decode", ex)
                    )
                }
                byRawId[raw.id] = complete(capture, persistence)
            }
        }

        return chunk.map { raw ->
            byRawId[raw.id]?.copy(eventId = raw.eventId) ?: ParsedCapture(
                rawId = raw.id,
                records = emptyList(),
                isCompleted = true,
                result = ParseResult.Ignored("Unhandled raw item")
            )
        }
    }

    internal fun parseCanonical(raw: RawData, manifest: PluginManifest?): ParsedCapture {
        return try {
            val text = String(RawPayloadCodec.decode(raw), Charsets.UTF_8)
            val dto = gson.fromJson(text, PluginItemResultDto::class.java)
                ?: return ParsedCapture(
                    rawId = raw.id,
                    records = emptyList(),
                    result = ParseResult.Failure(listOf(ParseDiagnostic("canonical.decode", "Empty canonical envelope")))
                )
            decodeItemResult(raw.id, dto, manifest)
        } catch (e: Exception) {
            ParsedCapture(
                rawId = raw.id,
                records = emptyList(),
                result = ParseResult.failure("canonical.decode", e)
            )
        }
    }

    internal fun decodeItemResult(
        rawId: Long,
        dto: PluginItemResultDto,
        manifest: PluginManifest?
    ): ParsedCapture {
        // Defensive null-coalescing: Gson reflection can write nulls into Kotlin non-null fields
        // when incoming JSON explicitly contains `"field": null`.
        @Suppress("USELESS_ELVIS")
        val rawStatus = (dto.status ?: "").trim().uppercase()
        @Suppress("USELESS_ELVIS")
        val rawDiagnostics = dto.diagnostics ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val rawRecords = dto.records ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val rawPatches = dto.patches ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val rawVisits = dto.readVisits ?: emptyList()

        val diagnostics = rawDiagnostics.mapNotNull { diag ->
            @Suppress("SENSELESS_COMPARISON")
            if (diag == null) null
            else ParseDiagnostic((diag.stage ?: "").ifBlank { "plugin" }, diag.message ?: "")
        }.toMutableList()
        if (rawStatus == "IGNORED") {
            return ParsedCapture(
                rawId = rawId,
                records = emptyList(),
                result = ParseResult.Ignored(dto.reason ?: "Ignored by plugin")
            )
        }
        if (rawStatus !in setOf("SUCCESS", "PARTIAL", "FAILURE")) {
            return ParsedCapture(rawId, emptyList(), result = ParseResult.Failure(
                listOf(ParseDiagnostic("plugin.contract", "Missing or invalid result status"))
            ))
        }
        if (rawStatus == "FAILURE") {
            if (diagnostics.isEmpty()) {
                diagnostics.add(ParseDiagnostic("plugin.failure", dto.reason ?: "Plugin returned failure"))
            }
            return ParsedCapture(
                rawId = rawId,
                records = emptyList(),
                result = ParseResult.Failure(diagnostics)
            )
        }

        val records = ArrayList<UniversalRecord>(rawRecords.size)
        val upsertFlags = HashMap<Int, Boolean>()
        val visitKeys = HashMap<Int, String>()

        for (recDto in rawRecords) {
            @Suppress("SENSELESS_COMPARISON")
            if (recDto == null) {
                diagnostics.add(ParseDiagnostic("plugin.contract", "Null record"))
                continue
            }
            when (val conv = PluginRecordConverter.convert(recDto, manifest)) {
                is PluginRecordConverter.ConversionResult.Ok -> {
                    val rec = conv.converted.record
                    val idx = records.size
                    records.add(rec)
                    if (conv.converted.upsertOnly) upsertFlags[idx] = true
                    conv.converted.readVisitKey?.let { visitKeys[idx] = it }
                }
                is PluginRecordConverter.ConversionResult.Invalid -> {
                    diagnostics.add(ParseDiagnostic("plugin.contract", conv.reason))
                }
            }
        }

        if (rawStatus == "PARTIAL" && diagnostics.isEmpty()) {
            diagnostics.add(ParseDiagnostic("plugin.partial", dto.reason ?: "Partial parse"))
        }

        val declaredPlatforms = manifest?.platforms?.map { it.platformId }?.toSet().orEmpty()
        val defaultVisitPlatform = manifest?.platforms?.firstOrNull()?.platformId?.takeIf { it.isNotBlank() }
            ?: records.firstOrNull()?.platform.orEmpty()
        val visits = rawVisits.mapNotNull { v ->
            @Suppress("SENSELESS_COMPARISON")
            if (v == null) return@mapNotNull null
            @Suppress("USELESS_ELVIS")
            val postId = (v.postId ?: "").trim()
            @Suppress("USELESS_ELVIS")
            val visitPlatform = (v.platform ?: "").trim().ifBlank { defaultVisitPlatform }
            if (postId.isBlank() || visitPlatform.isBlank()) return@mapNotNull null
            if (declaredPlatforms.isNotEmpty() && visitPlatform !in declaredPlatforms) return@mapNotNull null
            if (!postId.startsWith("${visitPlatform}_")) return@mapNotNull null
            DeferredReadVisit(
                platform = visitPlatform,
                postId = postId,
                token = v.token,
                captureTime = v.captureTime
            )
        }

        @Suppress("SENSELESS_COMPARISON")
        val validatedPatches = rawPatches.mapNotNull { p ->
            if (p == null || p.platform == null || p.platformId == null || p.matchParentId == null ||
                p.matchRecordType == null || p.matchExtraKey == null || p.matchExtraValue == null
            ) return@mapNotNull null
            val platform = p.platform.trim()
            val id = p.platformId.trim()
            val parent = p.matchParentId.trim()
            if (declaredPlatforms.isNotEmpty() && platform !in declaredPlatforms) return@mapNotNull null
            if (platform.isNotEmpty() && listOf(id, parent).any { it.isNotEmpty() && !it.startsWith("${platform}_") }) {
                return@mapNotNull null
            }
            if (id.isEmpty() && parent.isEmpty() && (p.matchRecordType.isBlank() || p.matchExtraKey.isBlank())) {
                return@mapNotNull null
            }
            p.copy(platform = platform, platformId = id, matchParentId = parent)
        }
        if (validatedPatches.size != rawPatches.size || visits.size != rawVisits.size) {
            diagnostics.add(ParseDiagnostic("plugin.contract", "Invalid patch or read visit"))
        }
        val parseResult = ParseResult.decoded(records, diagnostics)

        return ParsedCapture(
            rawId = rawId,
            records = records,
            result = parseResult,
            parsedRecords = records.map { it.copy() },
            patches = validatedPatches,
            readVisits = visits,
            upsertOnlyFlags = upsertFlags,
            readVisitKeys = visitKeys
        )
    }

    private fun resolvePlugin(raw: RawData): InstalledPlugin? {
        raw.pluginId?.takeIf { it.isNotBlank() }?.let { pid ->
            return DynamicPlatformRegistry.findActivePluginForId(pid)
        }
        return DynamicPlatformRegistry.findActivePluginsForHostPackage(raw.hostApp).firstOrNull()
    }

    fun complete(capture: ParsedCapture, persistence: RecordPersistence): ParsedCapture {
        if (capture.isCompleted) return capture
        if (capture.result !is ParseResult.Failure && capture.result !is ParseResult.Ignored) {
            persistence.completeChunk(capture.records)
        }
        return capture.copy(isCompleted = true)
    }

    fun persist(captures: List<ParsedCapture>, persistence: RecordPersistence): LongArray {
        check(captures.all { it.isCompleted }) { "Complete every capture before starting chunk writes" }
        val processedRawIds = ArrayList<Long>(captures.size)
        val chunkPatches = ArrayList<PluginRecordPatchDto>()
        for (capture in captures) {
            if (capture.result !is ParseResult.Failure && capture.result !is ParseResult.Ignored) {
                val hasDeferredRecords = capture.parsedRecords.any { isDeferredVisitRecord(it) }
                if (capture.readVisits.isNotEmpty() || hasDeferredRecords) {
                    persistence.captureDeferredVisits(
                        capture.rawId, capture.parsedRecords, capture.readVisits, System.currentTimeMillis(), capture.eventId
                    )
                }
                val occurrences = mutableMapOf<Pair<String, String>, Int>()
                for ((index, record) in capture.records.withIndex()) {
                    val role = record.platform to record.platformId
                    val occurrence = occurrences.getOrDefault(role, 0)
                    occurrences[role] = occurrence + 1
                    val original = capture.parsedRecords.getOrNull(index) ?: record.copy()
                    val visitKey = capture.readVisitKeys[index]
                    val key = if (visitKey != null) {
                        "visit:${record.platform}:${record.platformId}:$visitKey"
                    } else {
                        rawSnapshotKey(capture.rawId, original, occurrence, capture.eventId)
                    }
                    val upsertOnly = capture.upsertOnlyFlags[index] == true
                    persistence.persistCompleted(record, original, key, upsertOnly = upsertOnly)
                }
                if (capture.patches.isNotEmpty()) {
                    chunkPatches.addAll(capture.patches)
                }
            }
            if (capture.result.consumeRaw) processedRawIds.add(capture.rawId)
        }
        // Second pass: apply all patches after every capture in this chunk is persisted so
        // cross-capture patches within the same chunk always find their target records.
        for (patch in chunkPatches) {
            persistence.applyPatch(patch)
        }
        return processedRawIds.toLongArray()
    }
}
