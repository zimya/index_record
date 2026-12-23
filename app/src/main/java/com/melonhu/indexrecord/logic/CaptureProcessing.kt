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
    val upsertOnlyFlags: Map<Pair<String, String>, Boolean> = emptyMap(),
    val readVisitKeys: Map<Pair<String, String>, String> = emptyMap()
)

internal fun rawSnapshotKey(rawId: Long, record: UniversalRecord, occurrence: Int): String =
    "raw:$rawId:${record.platform.length}:${record.platform}:${record.platformId}:$occurrence"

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
            if (PluginProtocol.isCanonicalContentType(raw.contentType)) {
                val plugin = resolvePlugin(raw)
                val capture = parseCanonical(raw, plugin?.manifest)
                byRawId[raw.id] = complete(capture, persistence)
                continue
            }

            val plugin = resolvePlugin(raw)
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
            val resultById = batchResult.getOrNull()?.associateBy { it.rawId }.orEmpty()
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
                val itemDto = resultById[raw.id]
                if (itemDto == null) {
                    byRawId[raw.id] = ParsedCapture(
                        rawId = raw.id,
                        records = emptyList(),
                        isCompleted = true,
                        result = ParseResult.Failure(listOf(ParseDiagnostic("plugin.ipc", "Missing result for rawId=${raw.id}")))
                    )
                    continue
                }
                val capture = decodeItemResult(raw.id, itemDto, plugin.manifest)
                byRawId[raw.id] = complete(capture, persistence)
            }
        }

        return chunk.map { raw ->
            byRawId[raw.id] ?: ParsedCapture(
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
        val status = dto.status.trim().uppercase()
        val diagnostics = dto.diagnostics.map { ParseDiagnostic(it.stage.ifBlank { "plugin" }, it.message) }.toMutableList()
        if (status == "IGNORED") {
            return ParsedCapture(
                rawId = rawId,
                records = emptyList(),
                result = ParseResult.Ignored(dto.reason ?: "Ignored by plugin")
            )
        }
        if (status == "FAILURE") {
            if (diagnostics.isEmpty()) {
                diagnostics.add(ParseDiagnostic("plugin.failure", dto.reason ?: "Plugin returned failure"))
            }
            return ParsedCapture(
                rawId = rawId,
                records = emptyList(),
                result = ParseResult.Failure(diagnostics)
            )
        }

        val records = ArrayList<UniversalRecord>(dto.records.size)
        val upsertFlags = HashMap<Pair<String, String>, Boolean>()
        val visitKeys = HashMap<Pair<String, String>, String>()

        for (recDto in dto.records) {
            when (val conv = PluginRecordConverter.convert(recDto, manifest)) {
                is PluginRecordConverter.ConversionResult.Ok -> {
                    val rec = conv.converted.record
                    records.add(rec)
                    val role = rec.platform to rec.platformId
                    if (conv.converted.upsertOnly) upsertFlags[role] = true
                    conv.converted.readVisitKey?.let { visitKeys[role] = it }
                }
                is PluginRecordConverter.ConversionResult.Invalid -> {
                    diagnostics.add(ParseDiagnostic("plugin.contract", conv.reason))
                }
            }
        }

        val parseResult = when {
            status == "PARTIAL" && records.isNotEmpty() -> {
                if (diagnostics.isEmpty()) diagnostics.add(ParseDiagnostic("plugin.partial", dto.reason ?: "Partial parse"))
                ParseResult.Partial(records, diagnostics)
            }
            diagnostics.isNotEmpty() && records.isEmpty() -> ParseResult.Failure(diagnostics)
            diagnostics.isNotEmpty() -> ParseResult.Partial(records, diagnostics)
            else -> ParseResult.Success(records)
        }

        val defaultVisitPlatform = manifest?.platforms?.firstOrNull()?.platformId?.takeIf { it.isNotBlank() } ?: "reddit"
        val visits = dto.readVisits.mapNotNull { v ->
            if (v.postId.isBlank()) null
            else DeferredReadVisit(
                platform = v.platform.ifBlank { defaultVisitPlatform },
                postId = v.postId,
                token = v.token,
                captureTime = v.captureTime
            )
        }

        return ParsedCapture(
            rawId = rawId,
            records = records,
            result = parseResult,
            parsedRecords = records.map { it.copy() },
            patches = dto.patches,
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
        for (capture in captures) {
            if (capture.result !is ParseResult.Failure && capture.result !is ParseResult.Ignored) {
                if (capture.readVisits.isNotEmpty()) {
                    persistence.captureDeferredVisits(
                        capture.rawId, capture.parsedRecords, capture.readVisits, System.currentTimeMillis()
                    )
                }
                val originals = capture.parsedRecords.groupBy { it.platform to it.platformId }
                val occurrences = mutableMapOf<Pair<String, String>, Int>()
                for (record in capture.records) {
                    val role = record.platform to record.platformId
                    val occurrence = occurrences.getOrDefault(role, 0)
                    occurrences[role] = occurrence + 1
                    val original = originals[role]?.getOrNull(occurrence) ?: record.copy()
                    val visitKey = capture.readVisitKeys[role]
                    val key = if (visitKey != null) {
                        "visit:${record.platform}:${record.platformId}:$visitKey"
                    } else {
                        rawSnapshotKey(capture.rawId, record, occurrence)
                    }
                    val upsertOnly = capture.upsertOnlyFlags[role] == true
                    persistence.persistCompleted(record, original, key, upsertOnly = upsertOnly)
                }
                for (patch in capture.patches) {
                    persistence.applyPatch(patch)
                }
            }
            if (capture.result.consumeRaw) processedRawIds.add(capture.rawId)
        }
        return processedRawIds.toLongArray()
    }
}
