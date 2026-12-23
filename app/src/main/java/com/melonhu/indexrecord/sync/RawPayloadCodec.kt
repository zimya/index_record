package com.melonhu.indexrecord.sync

import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RawData
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Lossless payload codec for RawData storage.
 * Uses contentType + UTF-8 validity check rather than platform hardcoding so any plugin's
 * protobuf, gRPC, or binary payload survives storage without corruption.
 */
object RawPayloadCodec {
    const val ENCODING_UTF8 = "utf8"
    const val ENCODING_BASE64 = "base64"

    data class EncodedPayload(val text: String, val encoding: String)

    fun encode(bytes: ByteArray, hostApp: String): String =
        encodeWithMetadata(bytes, contentType = "", hostApp = hostApp).text

    fun encodeWithMetadata(
        bytes: ByteArray,
        contentType: String = "",
        hostApp: String = ""
    ): EncodedPayload {
        val ct = contentType.trim().lowercase()
        val isExplicitText = ct.startsWith("application/json") ||
            ct.startsWith("text/") ||
            com.melonhu.indexrecord.plugin.PluginProtocol.isCanonicalContentType(contentType)
        val binary = !isExplicitText && (isBinaryContentType(contentType) || !isValidUtf8(bytes))
        return if (binary) {
            if (PlatformCatalog.platformForPackage(hostApp) == "tieba" && contentType.isBlank()) {
                // Preserve legacy Tieba JSON envelope compatibility when contentType is omitted on binary protobuf.
                EncodedPayload(
                    text = "{\"encoding\":\"base64\",\"body\":\"${Base64.getEncoder().encodeToString(bytes)}\"}",
                    encoding = ENCODING_UTF8
                )
            } else {
                EncodedPayload(
                    text = Base64.getEncoder().encodeToString(bytes),
                    encoding = ENCODING_BASE64
                )
            }
        } else {
            EncodedPayload(
                text = String(bytes, StandardCharsets.UTF_8),
                encoding = ENCODING_UTF8
            )
        }
    }

    fun decode(raw: RawData): ByteArray {
        return if (raw.payloadEncoding == ENCODING_BASE64) {
            runCatching { Base64.getDecoder().decode(raw.json) }
                .getOrElse { raw.json.toByteArray(StandardCharsets.UTF_8) }
        } else {
            raw.json.toByteArray(StandardCharsets.UTF_8)
        }
    }

    internal fun isBinaryContentType(contentType: String): Boolean {
        val ct = contentType.trim().lowercase()
        if (ct.isEmpty()) return false
        return ct.startsWith("application/octet-stream") ||
            ct.startsWith("application/x-protobuf") ||
            ct.startsWith("application/protobuf") ||
            ct.startsWith("application/grpc") ||
            ct.contains("encoding=binary")
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: Exception) {
            false
        }
    }
}
