package com.melonhu.indexrecord.plugin

import com.google.gson.Gson
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.logic.CaptureProcessing
import com.melonhu.indexrecord.logic.MemoryRecordRepository
import com.melonhu.indexrecord.logic.ParseResult
import com.melonhu.indexrecord.logic.PluginRecordConverter
import com.melonhu.indexrecord.logic.RecordPersistence
import com.melonhu.indexrecord.network.PlatformImageInterceptor
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.presentation.StatisticsSurface
import com.melonhu.indexrecord.presentation.recordStatistics
import com.melonhu.indexrecord.sync.CaptureQueue
import com.melonhu.indexrecord.sync.RawPayloadCodec
import com.melonhu.indexrecord.sync.RootQueueSyncer
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PluginSystemTest {

    private val gson = Gson()

    @After
    fun tearDown() {
        DynamicPlatformRegistry.update(emptyList(), emptyMap())
    }

    private fun sampleManifestJson(
        pluginId: String = "com.example.indexrecord.plugin.mastodon",
        targetPkg: String = "org.joinmastodon.android"
    ) = """
        {
          "schemaVersion": 1,
          "pluginId": "$pluginId",
          "name": "Mastodon 插件",
          "author": "Community",
          "protocolVersion": 1,
          "capabilities": {
            "pipelineMode": "RAW_AND_PARSER",
            "rootPullSupported": true
          },
          "platforms": [
            {
              "platformId": "mastodon",
              "displayName": "长毛象",
              "brandColor": "#6364FF",
              "defaultPackage": "$targetPkg",
              "targetPackages": [
                { "packageName": "$targetPkg", "label": "Mastodon" }
              ],
              "recordTypes": [
                { "type": "post", "label": "嘟文", "role": "PRIMARY", "supportsLocalReplies": true },
                { "type": "comment", "label": "回复", "role": "SECONDARY", "supportsLocalReplies": true }
              ],
              "imageRules": [
                {
                  "hostSuffix": "mastodon.social",
                  "upgradeHttps": true,
                  "headers": {
                    "Referer": "https://mastodon.social/",
                    "Authorization": "Bearer forbidden"
                  }
                }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun manifestCodecValidatesSanitizesAndRejectsBlockedSystemPackages() {
        val valid = PluginManifestCodec.decodeAndValidate(
            sampleManifestJson(),
            expectedPackageName = "com.example.indexrecord.plugin.mastodon"
        )
        assertTrue(valid is PluginManifestCodec.DecodeResult.Valid)
        val manifest = (valid as PluginManifestCodec.DecodeResult.Valid).manifest
        // Forbidden Authorization header must be stripped while Referer is retained.
        val headers = manifest.platforms.single().imageRules.single().headers
        assertEquals("https://mastodon.social/", headers["Referer"])
        assertNull(headers["Authorization"])

        val blocked = PluginManifestCodec.decodeAndValidate(
            sampleManifestJson(targetPkg = "com.android.systemui"),
            expectedPackageName = "com.example.indexrecord.plugin.mastodon"
        )
        assertTrue(blocked is PluginManifestCodec.DecodeResult.Invalid)
    }

    @Test
    fun dynamicRegistryDrivesCatalogPolicyImageInterceptorAndStandardMetadata() {
        val manifest = (PluginManifestCodec.decodeAndValidate(sampleManifestJson()) as PluginManifestCodec.DecodeResult.Valid).manifest
        val installed = InstalledPlugin(
            pluginId = manifest.pluginId,
            packageName = manifest.pluginId,
            serviceClassName = ".SampleService",
            versionName = "1.0.0",
            versionCode = 1,
            signingCertSha256 = "AA:BB",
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
        DynamicPlatformRegistry.update(listOf(installed), emptyMap())

        assertEquals("长毛象", PlatformCatalog.displayName("mastodon"))
        assertEquals("嘟文", PlatformCatalog.typeLabel("mastodon", "post"))
        assertTrue(RecordContentPolicy.isPrimaryContent("mastodon", "post"))
        assertFalse(RecordContentPolicy.isPrimaryContent("mastodon", "comment"))

        val rewritten = PlatformImageInterceptor.rewrite(
            Request.Builder().url("http://files.mastodon.social/a.jpg").build()
        )
        assertEquals("https", rewritten.url.scheme)
        assertEquals("https://mastodon.social/", rewritten.header("Referer"))

        val dto = PluginRecordDto(
            platform = "mastodon",
            recordType = "post",
            platformId = "mastodon_post_99",
            content = "Hello **Mastodon**",
            contentFormat = RecordBodyFormat.MARKDOWN.storageValue,
            stdMetadata = StandardMetadataDto(likeCount = 42, replyCount = 7, ipLocation = "Tokyo", likeLabel = "星标")
        )
        val converted = PluginRecordConverter.convert(dto, manifest)
        assertTrue(converted is PluginRecordConverter.ConversionResult.Ok)
        val record = (converted as PluginRecordConverter.ConversionResult.Ok).converted.record
        val stats = recordStatistics(record, StatisticsSurface.DETAIL)
        assertEquals(42L, stats.first().value)
        assertEquals("星标", stats.first().label)
        assertTrue(stats.any { it.text == "Tokyo" })
    }

    @Test
    fun converterRejectsCrossPlatformSpoofingAndInvalidFormat() {
        val manifest = (PluginManifestCodec.decodeAndValidate(sampleManifestJson()) as PluginManifestCodec.DecodeResult.Valid).manifest
        val spoofed = PluginRecordDto(
            platform = "zhihu",
            recordType = "answer",
            platformId = "zhihu_answer_1",
            contentFormat = "plain_text"
        )
        assertTrue(PluginRecordConverter.convert(spoofed, manifest) is PluginRecordConverter.ConversionResult.Invalid)

        val badPrefix = PluginRecordDto(
            platform = "mastodon",
            recordType = "post",
            platformId = "wrong_1",
            contentFormat = "plain_text"
        )
        assertTrue(PluginRecordConverter.convert(badPrefix, manifest) is PluginRecordConverter.ConversionResult.Invalid)
    }

    @Test
    fun captureProcessingHandlesCanonicalDirectEmitAndRawBinaryCodec() {
        val manifest = (PluginManifestCodec.decodeAndValidate(sampleManifestJson()) as PluginManifestCodec.DecodeResult.Valid).manifest
        val installed = InstalledPlugin(
            pluginId = manifest.pluginId,
            packageName = manifest.pluginId,
            serviceClassName = ".SampleService",
            versionName = "1.0.0",
            versionCode = 1,
            signingCertSha256 = "AA:BB",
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
        DynamicPlatformRegistry.update(listOf(installed), emptyMap())

        val envelope = PluginItemResultDto(
            rawId = 7L,
            status = "SUCCESS",
            records = listOf(
                PluginRecordDto(
                    platform = "mastodon",
                    recordType = "post",
                    platformId = "mastodon_post_777",
                    content = "Direct emitted post",
                    contentFormat = "plain_text"
                )
            )
        )
        val raw = RawData(
            id = 7L,
            url = "https://mastodon.social/api/v1/statuses/777",
            json = gson.toJson(envelope),
            hostApp = "org.joinmastodon.android",
            pluginId = manifest.pluginId,
            contentType = "${PluginProtocol.CONTENT_TYPE_CANONICAL_PREFIX};version=1"
        )
        val repo = MemoryRecordRepository()
        val persistence = RecordPersistence(repo)
        val processing = CaptureProcessing(contextProvider = { null })
        val captures = processing.parseChunk(listOf(raw), persistence) { _, e -> throw e }
        assertTrue(captures.single().result is ParseResult.Success)
        val consumed = processing.persist(captures, persistence)
        assertArrayEquals(longArrayOf(7L), consumed)
        assertEquals("Direct emitted post", repo.find("mastodon_post_777")?.content)

        // Binary payload lossless roundtrip
        val protoBytes = byteArrayOf(0x08, 0x96.toByte(), 0x01, 0xFF.toByte(), 0x00)
        val encoded = RawPayloadCodec.encodeWithMetadata(protoBytes, "application/x-protobuf", "org.joinmastodon.android")
        assertEquals(RawPayloadCodec.ENCODING_BASE64, encoded.encoding)
        val decoded = RawPayloadCodec.decode(RawData(json = encoded.text, payloadEncoding = encoded.encoding))
        assertArrayEquals(protoBytes, decoded)
    }

    @Test
    fun rootQueueSyncerV2IsolatesPluginsAndRejectsSymlinks() = runBlocking {
        val root = Files.createTempDirectory("ir_root_v2_test").toFile()
        try {
            val pkg = "org.joinmastodon.android"
            val pluginA = "com.example.indexrecord.plugin.a"
            val pluginB = "com.example.indexrecord.plugin.b"
            val dirA = File(root, "$pkg/cache/${PluginProtocol.QUEUE_DIR}/$pluginA").apply { mkdirs() }
            val dirB = File(root, "$pkg/cache/${PluginProtocol.QUEUE_DIR}/$pluginB").apply { mkdirs() }

            // Enqueue valid capture for pluginA and pluginB
            CaptureQueue(dirA) { _, _ -> }.enqueue(
                "https://a.example/1", "{\"a\":1}".toByteArray(), "application/json", pkg, 1000L, pluginA
            )
            CaptureQueue(dirB) { _, _ -> }.enqueue(
                "https://b.example/2", "{\"b\":2}".toByteArray(), "application/json", pkg, 2000L, pluginB
            )

            // Attempt symlink attack inside pluginA queue dir
            val secret = File(root, "secret.txt").apply { writeText("TOP_SECRET") }
            Files.createSymbolicLink(File(dirA, "9999_evil.bin").toPath(), secret.toPath())
            File(dirA, "9999_evil.meta").writeText("https://evil\n$pkg\napplication/json\n9999\n$pluginA\n")

            val pulled = mutableListOf<RootQueueSyncer.CapturedItem>()
            val result = RootQueueSyncer.syncTargets(
                dataRootPath = root.absolutePath,
                targets = listOf(
                    RootQueueSyncer.ScanTarget(pkg, pluginA),
                    RootQueueSyncer.ScanTarget(pkg, pluginB)
                ),
                suCommand = listOf("/bin/sh"),
                logger = { _, _ -> },
                onCommitBatch = { batch ->
                    pulled.addAll(batch)
                    batch.map { RootQueueSyncer.QueueEntryRef(it.pkg, it.token, it.pluginId) }
                }
            )

            assertTrue(result is RootQueueSyncer.SyncResult.Success)
            val success = result as RootQueueSyncer.SyncResult.Success
            assertEquals(2, success.pulled)
            assertEquals(2, success.deleted)
            assertEquals(setOf(pluginA, pluginB), pulled.map { it.pluginId }.toSet())
            assertTrue(pulled.none { String(it.payloadBytes).contains("TOP_SECRET") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun nativeHostAppManifestValidationAndHealthStateWorkWithoutLsposed() {
        val validNativeJson = """
            {
              "schemaVersion": 1,
              "pluginId": "com.example.opensourceapp",
              "name": "Example 原生适配",
              "protocolVersion": 1,
              "capabilities": {
                "integrationMode": "NATIVE_HOST_APP",
                "pipelineMode": "CANONICAL_DIRECT",
                "rootPullSupported": true
              },
              "platforms": [
                {
                  "platformId": "example",
                  "displayName": "Example",
                  "defaultPackage": "com.example.opensourceapp",
                  "targetPackages": [
                    { "packageName": "com.example.opensourceapp", "label": "Example" }
                  ],
                  "recordTypes": [
                    { "type": "post", "label": "帖子", "role": "PRIMARY" }
                  ]
                }
              ]
            }
        """.trimIndent()
        val decoded = PluginManifestCodec.decodeAndValidate(
            validNativeJson,
            expectedPackageName = "com.example.opensourceapp"
        )
        assertTrue(decoded is PluginManifestCodec.DecodeResult.Valid)
        val manifest = (decoded as PluginManifestCodec.DecodeResult.Valid).manifest
        assertEquals(IntegrationMode.NATIVE_HOST_APP, manifest.capabilities.resolvedIntegrationMode)

        // NATIVE_HOST_APP must not claim another app's package in targetPackages
        val hijackedJson = validNativeJson.replace(
            """"packageName": "com.example.opensourceapp", "label": "Example"""",
            """"packageName": "com.other.app", "label": "Other""""
        )
        assertTrue(
            PluginManifestCodec.decodeAndValidate(
                hijackedJson,
                expectedPackageName = "com.example.opensourceapp"
            ) is PluginManifestCodec.DecodeResult.Invalid
        )

        val activeNative = InstalledPlugin(
            pluginId = manifest.pluginId,
            packageName = manifest.pluginId,
            serviceClassName = ".IndexRecordBridgeService",
            versionName = "1.0.0",
            versionCode = 1,
            signingCertSha256 = "CC:DD",
            trustLevel = PluginTrustLevel.LOCAL,
            manifest = manifest,
            declaredPermissions = listOf("android.permission.INTERNET"),
            hasInternetPermission = true,
            enabled = true,
            rootPullAuthorized = false,
            trustConfirmed = true,
            protocolCompatible = true,
            circuitOpen = false,
            consecutiveFailures = 0,
            lastError = null,
            runtimeStatus = PluginRuntimeStatus(
                lsposedActive = false,
                nativeIntegrated = true,
                frameworkName = "原生适配",
                activeScopes = setOf(manifest.pluginId),
                reachable = false,
                statusSource = RuntimeStatusSource.NATIVE_INTEGRATION
            )
        )
        assertTrue(activeNative.isNativeHostApp)
        assertTrue(activeNative.runtimeStatus.isActive)
        assertEquals(PluginHealthState.ACTIVE, activeNative.healthState)

        val disabledNative = activeNative.copy(
            runtimeStatus = activeNative.runtimeStatus.copy(nativeIntegrated = false, reachable = true)
        )
        assertFalse(disabledNative.runtimeStatus.isActive)
        assertEquals(PluginHealthState.INACTIVE_NATIVE, disabledNative.healthState)
    }

    @Test
    fun manifestSanitizesDangerousSchemesAndInvalidImageRules() {
        val json = """
            {
              "schemaVersion": 1,
              "pluginId": "com.example.indexrecord.plugin.rules",
              "name": "Rules Test",
              "protocolVersion": 1,
              "platforms": [
                {
                  "platformId": "rulesdemo",
                  "displayName": "Rules",
                  "targetPackages": [{ "packageName": "com.example.rules" }],
                  "recordTypes": [{ "type": "post", "label": "Post" }],
                  "deepLinkSchemes": ["file", "content", "intent", "javascript", "data", "rulesapp"],
                  "imageRules": [
                    { "hostSuffix": "com", "headers": { "Referer": "https://evil.example/" } },
                    { "hostSuffix": "cdn.example.com", "headers": { "Referer": "https://ok.example/\r\nX-Injected: 1", "User-Agent": "SafeAgent/1.0" } }
                  ]
                }
              ]
            }
        """.trimIndent()
        val decoded = PluginManifestCodec.decodeAndValidate(json) as PluginManifestCodec.DecodeResult.Valid
        val platform = decoded.manifest.platforms.single()
        assertEquals(listOf("rulesapp"), platform.deepLinkSchemes)
        assertEquals(1, platform.imageRules.size)
        val rule = platform.imageRules.single()
        assertEquals("cdn.example.com", rule.hostSuffix)
        assertEquals(mapOf("User-Agent" to "SafeAgent/1.0"), rule.headers)
    }
}
