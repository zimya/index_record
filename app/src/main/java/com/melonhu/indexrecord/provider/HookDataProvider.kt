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
import com.melonhu.indexrecord.sync.RawPayloadCodec
import io.objectbox.Box
import java.io.File
import java.io.FileNotFoundException

class HookDataProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.melonhu.indexrecord.provider"
        val URI: Uri = Uri.parse("content://$AUTHORITY/raw_data")
        val PAYLOAD_URI: Uri = Uri.parse("content://$AUTHORITY/raw_payload")
        val HEARTBEAT_URI: Uri = Uri.parse("content://$AUTHORITY/heartbeat")
    }

    private lateinit var rawDataBox: Box<RawData>

    override fun onCreate(): Boolean {
        context?.let { ctx ->
            PluginDiscoveryManager.init(ctx)
            ObjectBox.init(ctx)
            rawDataBox = ObjectBox.store.boxFor(RawData::class.java)
            DiagnosticsRecorder.init(ctx)
        }
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (context == null) return null
        val segments = uri.pathSegments ?: return null
        if (segments.size != 2 || segments[0] != "raw_payload") return null
        if (!mode.contains("w")) throw FileNotFoundException()
        enforceCallerAllowed(pluginId = null)

        val token = segments[1]
        if (token.isBlank() || token.contains('/') || token.contains("..")) {
            throw SecurityException("Invalid payload token")
        }
        val dir = File(context!!.cacheDir, "hook_payload")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "$token.bin")
        return ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY
        )
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (!::rawDataBox.isInitialized) return null
        values ?: return null
        try {
            val pluginId = values.getAsString("pluginId").orEmpty()
            enforceCallerAllowed(pluginId.ifBlank { null })
            val host = values.getAsString("hostApp") ?: ""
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
            if (DiagnosticProtocol.isDiagnosticUrl(url)) {
                DiagnosticsRecorder.recordFrame(url, values.getAsString("json") ?: "")
                return Uri.withAppendedPath(uri, "diagnostic")
            }
            DiagnosticsRecorder.recordReceived(host)
            val timestamp = (values.getAsLong("timestamp")
                ?: values.getAsString("timestamp")?.toLongOrNull())
                ?: System.currentTimeMillis()
            val payloadToken = values.getAsString("payloadToken")
            val encoded = if (!payloadToken.isNullOrBlank()) {
                val dir = File(context!!.cacheDir, "hook_payload")
                val file = File(dir, "$payloadToken.bin")
                if (!file.exists()) return null
                val bytes = file.readBytes()
                file.delete()
                RawPayloadCodec.encodeWithMetadata(bytes, contentType, host)
            } else {
                RawPayloadCodec.EncodedPayload(
                    text = values.getAsString("json") ?: "",
                    encoding = RawPayloadCodec.ENCODING_UTF8
                )
            }

            val entity = RawData(
                url = url,
                json = encoded.text,
                hostApp = host,
                timestamp = timestamp,
                pluginId = pluginId.ifBlank { null },
                contentType = contentType.ifBlank { null },
                payloadEncoding = encoded.encoding
            )
            val id = rawDataBox.put(entity)
            return Uri.withAppendedPath(uri, id.toString())
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    private fun enforceCallerAllowed(pluginId: String?) {
        val ctx = context ?: return
        val uid = Binder.getCallingUid()
        if (uid == android.os.Process.myUid()) return
        val pkgs = ctx.packageManager.getPackagesForUid(uid)?.toSet().orEmpty()
        if (pluginId != null) {
            val plugin = DynamicPlatformRegistry.findActivePluginForId(pluginId)
                ?: throw SecurityException("plugin not active: $pluginId")
            val allow = plugin.manifest.allTargetPackages().toSet() + plugin.packageName
            if (pkgs.none { it in allow }) throw SecurityException("caller not allowed for $pluginId")
            return
        }
        val allow = DynamicPlatformRegistry.allowedCallerPackages(ctx.packageName)
        if (pkgs.none { it in allow }) throw SecurityException("caller not allowed")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
