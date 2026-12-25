package com.melonhu.indexrecord.search

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.google.gson.JsonParser
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.bodyFormat
import com.melonhu.indexrecord.markdown.collectImageUrls
import com.melonhu.indexrecord.markdown.contentToMdAst
import com.melonhu.indexrecord.network.PlatformImageInterceptor
import com.melonhu.indexrecord.settings.RecordSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal class ImageSearchProcessor(
    context: Context,
    private val maxCacheBytesProvider: () -> Long = { RecordSettings.imageCacheLimitBytes.value }
) {

    private val cacheDir = File(context.cacheDir, "search_image_cache").apply { mkdirs() }
    private val cache = ImageDiskCache(cacheDir)
    private val downloadSlots = Semaphore(8)
    private val downloadLocks = Array(128) { Mutex() }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .addInterceptor(PlatformImageInterceptor)
        .build()

    private val ocrRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /** A file in use by the OCR or vision worker must survive concurrent LRU eviction. */
    suspend fun withImage(imageUrl: String, allowed: () -> Boolean, consume: suspend (File?) -> Unit) {
        val url = imageUrl.trim()
        val target = File(cacheDir, "${sha256(url)}.img")
        var acquired = false
        try {
            val file = if (cache.acquireIfPresent(target)) {
                acquired = true
                target
            } else {
                val mutex = downloadLocks[(url.hashCode() and Int.MAX_VALUE) % downloadLocks.size]
                mutex.withLock {
                    val cached = cache.acquire(target)
                    acquired = true
                    if (cached) target else downloadSlots.withPermit {
                        if (!allowed()) return
                        download(url, target, allowed)
                    }
                }
            }
            consume(file)
        } finally {
            if (acquired) cache.release(target, maxCacheBytesProvider())
        }
    }

    private suspend fun download(cleanUrl: String, target: File, allowed: () -> Boolean): File? = withContext(Dispatchers.IO) {
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            return@withContext null
        }
        cacheDir.mkdirs()
        val tmp = File(cacheDir, "${target.name}.tmp")
        for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
            if (!allowed()) return@withContext null
            var shouldRetry = false
            try {
                val request = Request.Builder().url(cleanUrl).get().build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.w(TAG, "Image download HTTP ${response.code} (attempt $attempt) for $cleanUrl")
                        shouldRetry = response.code == 429 || response.code >= 500
                        if (!shouldRetry) return@withContext null
                    } else {
                        val body = response.body ?: return@withContext null
                        val contentLength = body.contentLength()
                        if (contentLength > MAX_DOWNLOAD_BYTES) {
                            Log.w(TAG, "Image too large ($contentLength bytes) for $cleanUrl")
                            return@withContext null
                        }
                        body.byteStream().use { input ->
                            FileOutputStream(tmp).use { output ->
                                val buffer = ByteArray(16 * 1024)
                                var total = 0L
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    total += read
                                    if (total > MAX_DOWNLOAD_BYTES) {
                                        tmp.delete()
                                        return@withContext null
                                    }
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                }
                if (!shouldRetry) {
                    if (tmp.length() <= 0L) {
                        tmp.delete()
                        return@withContext null
                    }
                    if (!tmp.renameTo(target)) throw IOException("Cannot publish image")
                    cache.published(target, maxCacheBytesProvider())
                    return@withContext target
                }
            } catch (e: IOException) {
                runCatching { tmp.delete() }
                shouldRetry = attempt < MAX_DOWNLOAD_ATTEMPTS
                Log.w(TAG, "Failed to download image (attempt $attempt): $cleanUrl", e)
                if (!shouldRetry) return@withContext null
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                Log.w(TAG, "Failed to download image: $cleanUrl", t)
                return@withContext null
            }
            if (shouldRetry && attempt < MAX_DOWNLOAD_ATTEMPTS) {
                if (!allowed()) return@withContext null
                delay(RETRY_BASE_DELAY_MS * attempt)
            }
        }
        null
    }

    suspend fun extractOcrText(imageFile: File): String? {
        val ocrBitmap = withContext(Dispatchers.Default) {
            decodeSampledBitmap(imageFile, maxDimension = 1024)
        } ?: return null

        return try {
            runOcr(ocrBitmap)
        } finally {
            if (!ocrBitmap.isRecycled) {
                ocrBitmap.recycle()
            }
        }
    }

    suspend fun encodeVisionBytes(imageFile: File): ByteArray? = withContext(Dispatchers.Default) {
        val bitmap = decodeSampledBitmap(imageFile, maxDimension = 512) ?: return@withContext null
        try {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
            out.toByteArray()
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    fun getCacheSizeBytes(): Long = cache.sizeBytes

    fun clearCache(): Long = cache.clear()

    fun trimCacheIfNeeded(): Long = cache.trim(maxCacheBytesProvider())

    private suspend fun runOcr(bitmap: Bitmap): String? = suspendCancellableCoroutine { cont ->
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        ocrRecognizer.process(inputImage)
            .addOnSuccessListener(DIRECT_EXECUTOR) { visionText ->
                if (cont.isActive) {
                    cont.resume(visionText.text.trim())
                }
            }
            .addOnFailureListener(DIRECT_EXECUTOR) { e ->
                Log.w(TAG, "ML Kit OCR failed", e)
                if (cont.isActive) {
                    cont.resume(null)
                }
            }
    }

    private fun decodeSampledBitmap(file: File, maxDimension: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (
                bounds.outWidth / sampleSize > maxDimension * 2 ||
                bounds.outHeight / sampleSize > maxDimension * 2
            ) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            scaleDownIfNeeded(decoded, maxDimension)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to decode bitmap ${file.name}", t)
            null
        }
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val maxSide = maxOf(width, height)
        if (maxSide <= maxDimension) return bitmap
        val ratio = maxDimension.toFloat() / maxSide.toFloat()
        val newW = (width * ratio).toInt().coerceAtLeast(1)
        val newH = (height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, newW, newH, true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val hex = (b.toInt() and 0xFF).toString(16)
                if (hex.length == 1) append('0')
                append(hex)
            }
        }
    }

    companion object {
        private val DIRECT_EXECUTOR = Executor { it.run() }
        private const val TAG = "ImageSearchProcessor"
        private const val MAX_DOWNLOAD_BYTES = 15L * 1024L * 1024L
        private const val MAX_DOWNLOAD_ATTEMPTS = 3
        private const val RETRY_BASE_DELAY_MS = 600L

        fun extractImageUrls(record: UniversalRecord): List<String> {
            val urls = LinkedHashSet<String>()
            runCatching {
                val format = record.bodyFormat()
                val ast = contentToMdAst(record.content, format.renderingFormat, format.enableMath)
                for (url in ast.collectImageUrls()) {
                    val trimmed = url.trim()
                    if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                        urls.add(trimmed)
                    }
                }
            }
            runCatching {
                if (record.extraMetadata.isNotBlank() && record.extraMetadata != "{}") {
                    val obj = JsonParser.parseString(record.extraMetadata).asJsonObject
                    fun addIfHttp(raw: String?) {
                        val value = raw?.trim().orEmpty()
                        if (value.startsWith("http://") || value.startsWith("https://")) {
                            urls.add(value)
                        }
                    }
                    fun addStringArray(arr: com.google.gson.JsonElement?) {
                        if (arr != null && arr.isJsonArray) {
                            arr.asJsonArray.forEach { el ->
                                if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                                    addIfHttp(el.asString)
                                }
                            }
                        }
                    }
                    obj.getAsJsonObject("_std")?.let { std ->
                        addIfHttp(std.get("cover_url")?.takeIf { it.isJsonPrimitive }?.asString)
                        addStringArray(std.get("images"))
                        std.getAsJsonObject("subject")?.let { sub ->
                            addIfHttp(sub.get("coverUrl")?.takeIf { it.isJsonPrimitive }?.asString)
                        }
                    }
                    for (key in listOf("title_image", "message_cover", "cover_url", "cover")) {
                        val value = obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                            ?.asString
                        addIfHttp(value)
                    }
                    addStringArray(obj.get("images"))
                    addStringArray(obj.get("media_urls"))
                }
            }
            return urls.toList()
        }
    }
}
