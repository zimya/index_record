package me.melon.record.sync

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.melon.record.ObjectBox
import me.melon.record.data.model.RawData
import me.melon.record.logic.DataProcessor
import java.nio.charset.StandardCharsets

object RootQueueSyncBridge {
    private const val TAG = "RootQueueSync"
    private const val ZHIHU_QUEUE_DIR = "/data/user/0/com.zhihu.android/cache/index_record_queue"

    data class QueueItem(
        val token: String,
        val url: String,
        val hostApp: String,
        val timestamp: Long,
        val payloadBytes: ByteArray
    )

    suspend fun hasRootAccess(): Boolean = withContext(Dispatchers.IO) {
        runCatching { runSuCommand("id -u").trim() == "0" }.getOrDefault(false)
    }

    suspend fun drainQueue(context: Context, maxItems: Int = 12): Int = withContext(Dispatchers.IO) {
        ObjectBox.init(context.applicationContext)
        val rawBox = ObjectBox.store.boxFor(RawData::class.java)
        val items = fetchQueueItems(maxItems)
        if (items.isEmpty()) return@withContext 0

        var imported = 0
        for (item in items) {
            try {
                rawBox.put(
                    RawData(
                        url = item.url,
                        json = String(item.payloadBytes, StandardCharsets.UTF_8),
                        hostApp = item.hostApp,
                        timestamp = item.timestamp
                    )
                )
                deleteQueueItem(item.token)
                imported++
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to import token=${item.token}", t)
            }
        }

        if (imported > 0) {
            DataProcessor.processPendingData()
        }
        imported
    }

    private fun fetchQueueItems(maxItems: Int): List<QueueItem> {
        val command = """
            DIR="$ZHIHU_QUEUE_DIR"
            count=0
            for meta in "${'$'}DIR"/*.meta; do
              [ -f "${'$'}meta" ] || continue
              token=${'$'}{meta##*/}
              token=${'$'}{token%.meta}
              bin="${'$'}DIR/${'$'}{token}.bin"
              [ -f "${'$'}bin" ] || continue
              printf '__ITEM__%s\n' "${'$'}token"
              base64 < "${'$'}meta" | tr -d '\n'
              printf '\n__PAYLOAD__%s\n' "${'$'}token"
              base64 < "${'$'}bin" | tr -d '\n'
              printf '\n__END__%s\n' "${'$'}token"
              count=${'$'}((count+1))
              [ "${'$'}count" -ge "$maxItems" ] && break
            done
        """.trimIndent()

        val output = runSuCommand(command)
        if (output.isBlank()) return emptyList()

        val lines = output.lines()
        val result = ArrayList<QueueItem>()
        var currentToken: String? = null
        var currentMetaBase64: String? = null
        var currentPayloadBase64: String? = null

        fun flushCurrent() {
            val token = currentToken ?: return
            val metaText = decodeBase64ToString(currentMetaBase64 ?: return)
            val payloadBytes = decodeBase64(currentPayloadBase64 ?: return)
            val metaLines = metaText.split("\n")
            val url = metaLines.getOrNull(0)?.trim().orEmpty()
            val hostApp = metaLines.getOrNull(1)?.trim().orEmpty().ifBlank { "com.zhihu.android" }
            val timestamp = metaLines.getOrNull(3)?.trim()?.toLongOrNull()
                ?: token.substringBefore('_').toLongOrNull()
                ?: System.currentTimeMillis()
            result.add(
                QueueItem(
                    token = token,
                    url = url,
                    hostApp = hostApp,
                    timestamp = timestamp,
                    payloadBytes = payloadBytes
                )
            )
        }

        for (line in lines) {
            when {
                line.startsWith("__ITEM__") -> {
                    currentToken = line.removePrefix("__ITEM__").trim()
                    currentMetaBase64 = null
                    currentPayloadBase64 = null
                }
                line.startsWith("__PAYLOAD__") -> {
                    // marker only
                }
                line.startsWith("__END__") -> {
                    flushCurrent()
                    currentToken = null
                    currentMetaBase64 = null
                    currentPayloadBase64 = null
                }
                currentToken != null && currentMetaBase64 == null -> {
                    currentMetaBase64 = line.trim()
                }
                currentToken != null && currentPayloadBase64 == null -> {
                    currentPayloadBase64 = line.trim()
                }
            }
        }

        return result
    }

    private fun deleteQueueItem(token: String) {
        if (!token.matches(Regex("[0-9_]+"))) return
        runSuCommand(
            """
            DIR="$ZHIHU_QUEUE_DIR"
            rm -f "${'$'}DIR/$token.meta" "${'$'}DIR/$token.bin"
            """.trimIndent()
        )
    }

    private fun decodeBase64ToString(value: String): String {
        return String(decodeBase64(value), StandardCharsets.UTF_8)
    }

    private fun decodeBase64(value: String): ByteArray {
        return Base64.decode(value, Base64.DEFAULT)
    }

    private fun runSuCommand(command: String): String {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val code = process.waitFor()
        if (code != 0) {
            throw IllegalStateException("su command failed($code): $output")
        }
        return output
    }
}
