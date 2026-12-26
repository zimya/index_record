package com.melonhu.indexrecord.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import com.melonhu.indexrecord.plugin.PluginProtocol
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.sync.RawPayloadCodec
import io.objectbox.Box
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException

class HookDataProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.melonhu.indexrecord.provider"
        val URI: Uri = Uri.parse("content://$AUTHORITY/raw_data")
        val PAYLOAD_URI: Uri = Uri.parse("content://$AUTHORITY/raw_payload")
        val HEARTBEAT_URI: Uri = Uri.parse("content://$AUTHORITY/heartbeat")
        private val SAFE_TOKEN_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")
    }

    private lateinit var rawDataBox: Box<RawData>

    override fun onCreate(): Boolean {
        context?.let { ctx ->
            RecordSettings.init(ctx)
            PluginDiscoveryManager.init(ctx)
            ObjectBox.init(ctx)
            rawDataBox = ObjectBox.store.boxFor(RawData::class.java)
            DiagnosticsRecorder.init(ctx)
        }
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: throw SecurityException("Provider context unavailable")
        val segments = uri.pathSegments ?: return null
        if (segments.size != 2 || segments[0] != "raw_payload") return null
        if (!mode.contains("w")) throw FileNotFoundException()
        enforceCallerAllowed(pluginId = null, claimedHostApp = null)

        val token = segments[1]
        val file = resolvePayloadFile(ctx, Binder.getCallingUid(), token)
        return ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY
        )
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        val ctx = context ?: return null
        if (!::rawDataBox.isInitialized) return null
        values ?: return null
        try {
            val pluginId = values.getAsString("pluginId").orEmpty()
            val host = values.getAsString("hostApp") ?: ""
            enforceCallerAllowed(pluginId.ifBlank { null }, host.ifBlank { null })
            if (uri.lastPathSegment == "heartbeat") {
                if (pluginId.isNotBlank() && host.isNotBlank()) {
                    val fw = values.getAsString("frameworkName")
                    PluginDiscoveryManager.recordObservedScope(pluginId, host, fw)
                }
                return Uri.withAppendedPath(uri, "ok")
            }
            if (pluginId.isNotBlank() && host.isNotBlank()) {
                PluginDiscoveryManager.recordObservedScope(pluginId, host)
            }
            val url = values.getAsString("url") ?: ""
            val contentType = values.getAsString("contentType") ?: ""
            val timestamp = (values.getAsLong("timestamp")
                ?: values.getAsString("timestamp")?.toLongOrNull())
                ?: System.currentTimeMillis()
            val payloadToken = values.getAsString("payloadToken")
            val tokenBytes = if (!payloadToken.isNullOrBlank()) {
                val file = resolvePayloadFile(ctx, Binder.getCallingUid(), payloadToken)
                if (!file.exists() || !file.isFile) return null
                try {
                    readBoundedBytes(file, PluginProtocol.MAX_SINGLE_PAYLOAD_BYTES)
                } finally {
                    file.delete()
                }
            } else {
                null
            }
            if (DiagnosticProtocol.isDiagnosticUrl(url)) {
                val frame = if (tokenBytes != null) String(tokenBytes, Charsets.UTF_8) else values.getAsString("json") ?: ""
                DiagnosticsRecorder.recordFrame(url, frame)
                return Uri.withAppendedPath(uri, "diagnostic")
            }
            val encoded = if (tokenBytes != null) {
                RawPayloadCodec.encodeWithMetadata(tokenBytes, contentType, host)
            } else {
                val inlineText = values.getAsString("json") ?: ""
                if (inlineText.toByteArray(Charsets.UTF_8).size > PluginProtocol.MAX_SINGLE_PAYLOAD_BYTES) {
                    throw SecurityException("Inline payload exceeds maximum size")
                }
                RawPayloadCodec.EncodedPayload(
                    text = inlineText,
                    encoding = RawPayloadCodec.ENCODING_UTF8
                )
            }

            val entity = RawData(
                eventId = java.util.UUID.randomUUID().toString(),
                url = url,
                json = encoded.text,
                hostApp = host,
                timestamp = timestamp,
                pluginId = pluginId.ifBlank { null },
                contentType = contentType.ifBlank { null },
                payloadEncoding = encoded.encoding
            )
            val id = rawDataBox.put(entity)
            DiagnosticsRecorder.recordReceived(host)
            return Uri.withAppendedPath(uri, id.toString())
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    private fun resolvePayloadFile(ctx: android.content.Context, callingUid: Int, token: String): File {
        if (!SAFE_TOKEN_REGEX.matches(token) || token.contains("..")) {
            throw SecurityException("Invalid payload token")
        }
        val uidDir = File(File(ctx.cacheDir, "hook_payload"), "u_$callingUid")
        if (!uidDir.exists()) uidDir.mkdirs()
        val file = File(uidDir, "$token.bin")
        val canonicalRoot = uidDir.canonicalPath + File.separator
        if (!file.canonicalPath.startsWith(canonicalRoot)) {
            throw SecurityException("Payload path escapes staging directory")
        }
        return file
    }

    private fun readBoundedBytes(file: File, maxBytes: Int): ByteArray {
        val len = file.length()
        if (len > maxBytes.toLong()) {
            throw IOException("Payload exceeds limit ($len > $maxBytes)")
        }
        val out = ByteArrayOutputStream(len.toInt().coerceIn(0, 64 * 1024))
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                total += n
                if (total > maxBytes) {
                    throw IOException("Payload exceeds limit ($total > $maxBytes)")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun enforceCallerAllowed(pluginId: String?, claimedHostApp: String?) {
        val ctx = context ?: throw SecurityException("Provider context unavailable")
        val uid = Binder.getCallingUid()
        if (uid == android.os.Process.myUid()) return
        PluginDiscoveryManager.awaitDiscovery()
        val pkgs = ctx.packageManager.getPackagesForUid(uid)?.toSet().orEmpty()
        if (pkgs.isEmpty()) throw SecurityException("Unknown caller UID")
        if (pluginId != null) {
            val plugin = DynamicPlatformRegistry.findActivePluginForId(pluginId)
                ?: throw SecurityException("plugin not active: $pluginId")
            val targetPkgs = plugin.manifest.allTargetPackages().toSet()
            val isPluginSelf = plugin.packageName in pkgs
            val isAllowedTarget = pkgs.any { it in targetPkgs }
            if (!isPluginSelf && !isAllowedTarget) {
                throw SecurityException("caller not allowed for $pluginId")
            }
            if (isPluginSelf && claimedHostApp != null && claimedHostApp !in pkgs && claimedHostApp !in targetPkgs) {
                throw SecurityException("hostApp not declared by $pluginId: $claimedHostApp")
            }
            if (!isPluginSelf && claimedHostApp != null && claimedHostApp !in pkgs) {
                throw SecurityException("hostApp spoofed: $claimedHostApp")
            }
            return
        }
        val allow = DynamicPlatformRegistry.allowedCallerPackages(ctx.packageName)
        if (pkgs.none { it in allow }) throw SecurityException("caller not allowed")
        val callerPlugins = DynamicPlatformRegistry.current.activePlugins.filter { it.packageName in pkgs }
        if (callerPlugins.isNotEmpty()) {
            val callerTargets = callerPlugins.flatMap { it.manifest.allTargetPackages() }.toSet()
            if (claimedHostApp != null && claimedHostApp !in pkgs && claimedHostApp !in callerTargets) {
                throw SecurityException("hostApp not allowed for plugin caller: $claimedHostApp")
            }
        } else if (claimedHostApp != null && claimedHostApp !in pkgs) {
            throw SecurityException("hostApp spoofed: $claimedHostApp")
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
