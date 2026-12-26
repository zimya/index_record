package com.melonhu.indexrecord.sync

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Log
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import com.melonhu.indexrecord.plugin.PluginProtocol
import io.objectbox.Box
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.IOException

object RecordSyncBridge : Binder() {
    private const val TAG = "RecordSyncBridge"
    const val DESCRIPTOR = "com.melonhu.indexrecord.sync.IRecordSyncBridge"
    const val TRANSACTION_SYNC_FILE = Binder.FIRST_CALL_TRANSACTION + 1
    const val TRANSACTION_SYNC_STRING = Binder.FIRST_CALL_TRANSACTION + 2
    const val TRANSACTION_SYNC_FILE_V2 = Binder.FIRST_CALL_TRANSACTION + 3

    @Volatile
    private var appContext: Context? = null
    private var rawDataBox: Box<RawData>? = null

    fun init(context: Context) {
        try {
            val app = context.applicationContext
            appContext = app
            PluginDiscoveryManager.init(app)
            ObjectBox.init(app)
            if (ObjectBox.store != null) {
                rawDataBox = ObjectBox.store.boxFor(RawData::class.java)
            }
            DiagnosticsRecorder.init(app)
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing RecordSyncBridge", e)
        }
    }

    fun attachToBundle(bundle: Bundle) {
        bundle.putBinder("sync_binder", this)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_SYNC_FILE -> {
                data.enforceInterface(DESCRIPTOR)
                val url = data.readString().orEmpty()
                val hostApp = data.readString().orEmpty()
                val timestamp = data.readLong()
                val hasPfd = data.readInt() != 0
                val pfd = if (hasPfd) ParcelFileDescriptor.CREATOR.createFromParcel(data) else null
                val success = handleFileTransfer(url, hostApp, "", "", timestamp, pfd)
                reply?.writeNoException()
                reply?.writeInt(if (success) 1 else 0)
                return true
            }
            TRANSACTION_SYNC_FILE_V2 -> {
                data.enforceInterface(DESCRIPTOR)
                val url = data.readString().orEmpty()
                val hostApp = data.readString().orEmpty()
                val contentType = data.readString().orEmpty()
                val pluginId = data.readString().orEmpty()
                val timestamp = data.readLong()
                val hasPfd = data.readInt() != 0
                val pfd = if (hasPfd) ParcelFileDescriptor.CREATOR.createFromParcel(data) else null
                val success = handleFileTransfer(url, hostApp, contentType, pluginId, timestamp, pfd)
                reply?.writeNoException()
                reply?.writeInt(if (success) 1 else 0)
                return true
            }
            TRANSACTION_SYNC_STRING -> {
                data.enforceInterface(DESCRIPTOR)
                val url = data.readString().orEmpty()
                val hostApp = data.readString().orEmpty()
                val timestamp = data.readLong()
                val json = data.readString().orEmpty()
                val success = if (isCallerAuthorized(hostApp, "")) {
                    saveRawData(url, hostApp, json, timestamp, "", "", RawPayloadCodec.ENCODING_UTF8)
                } else false
                reply?.writeNoException()
                reply?.writeInt(if (success) 1 else 0)
                return true
            }
            else -> return super.onTransact(code, data, reply, flags)
        }
    }

    private fun handleFileTransfer(
        url: String,
        hostApp: String,
        contentType: String,
        pluginId: String,
        timestamp: Long,
        pfd: ParcelFileDescriptor?
    ): Boolean {
        if (pfd == null) return false
        return try {
            if (!isCallerAuthorized(hostApp, pluginId)) {
                Log.w(TAG, "Rejected unauthorized Binder sync caller host=$hostApp plugin=$pluginId")
                return false
            }
            if (pluginId.isNotBlank() && hostApp.isNotBlank()) {
                PluginDiscoveryManager.recordObservedScope(pluginId, hostApp)
            }
            val bytes = readBoundedPfd(pfd, PluginProtocol.MAX_SINGLE_PAYLOAD_BYTES)
            if (DiagnosticProtocol.isDiagnosticUrl(url)) {
                DiagnosticsRecorder.recordFrame(url, String(bytes, Charsets.UTF_8))
                return true
            }
            val encoded = RawPayloadCodec.encodeWithMetadata(bytes, contentType, hostApp)
            saveRawData(url, hostApp, encoded.text, timestamp, pluginId, contentType, encoded.encoding)
        } catch (e: Exception) {
            Log.e(TAG, "Error reading payload from PFD", e)
            false
        } finally {
            try { pfd.close() } catch (_: Exception) {}
        }
    }

    private fun readBoundedPfd(pfd: ParcelFileDescriptor, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000L
        val poll = android.system.StructPollfd().apply {
            fd = pfd.fileDescriptor
            events = android.system.OsConstants.POLLIN.toShort()
        }
        val descriptors = arrayOf(poll)
        FileInputStream(pfd.fileDescriptor).use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0 || android.system.Os.poll(descriptors, remaining.toInt()) == 0) {
                    throw IOException("PFD read timed out")
                }
                val n = input.read(buf)
                if (n == -1) break
                total += n
                if (total > maxBytes) {
                    throw IOException("PFD payload exceeds limit ($total > $maxBytes)")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun isCallerAuthorized(hostApp: String, pluginId: String): Boolean {
        val ctx = appContext ?: return false
        val uid = Binder.getCallingUid()
        if (uid == android.os.Process.myUid()) return true
        PluginDiscoveryManager.awaitDiscovery()
        val callerPkgs = ctx.packageManager.getPackagesForUid(uid)?.toSet().orEmpty()
        if (callerPkgs.isEmpty()) return false
        if (pluginId.isNotBlank()) {
            val plugin = DynamicPlatformRegistry.findActivePluginForId(pluginId) ?: return false
            val targetPkgs = plugin.manifest.allTargetPackages().toSet()
            val isPluginSelf = plugin.packageName in callerPkgs
            val isTarget = callerPkgs.any { it in targetPkgs }
            if (!isPluginSelf && !isTarget) return false
            if (isPluginSelf && hostApp.isNotBlank() && hostApp !in callerPkgs && hostApp !in targetPkgs) return false
            if (!isPluginSelf && hostApp.isNotBlank() && hostApp !in callerPkgs) return false
            return true
        }
        val allowed = DynamicPlatformRegistry.allowedCallerPackages(ctx.packageName)
        if (callerPkgs.none { it in allowed }) return false
        val callerPlugins = DynamicPlatformRegistry.current.activePlugins.filter { it.packageName in callerPkgs }
        if (callerPlugins.isNotEmpty()) {
            val callerTargets = callerPlugins.flatMap { it.manifest.allTargetPackages() }.toSet()
            if (hostApp.isNotBlank() && hostApp !in callerPkgs && hostApp !in callerTargets) return false
        } else if (hostApp.isNotBlank() && hostApp !in callerPkgs) {
            return false
        }
        return true
    }

    private fun saveRawData(
        url: String,
        hostApp: String,
        json: String,
        timestamp: Long,
        pluginId: String,
        contentType: String,
        payloadEncoding: String
    ): Boolean {
        if (DiagnosticProtocol.isDiagnosticUrl(url)) {
            DiagnosticsRecorder.recordFrame(url, json)
            return true
        }
        if (json.isBlank()) return false
        DiagnosticsRecorder.recordReceived(hostApp)
        val box = rawDataBox ?: run {
            try {
                if (ObjectBox.store != null) {
                    ObjectBox.store.boxFor(RawData::class.java).also { rawDataBox = it }
                } else null
            } catch (_: Exception) {
                null
            }
        } ?: return false

        return try {
            val entity = RawData(
                eventId = java.util.UUID.randomUUID().toString(),
                url = url,
                json = json,
                hostApp = hostApp,
                timestamp = if (timestamp > 0) timestamp else System.currentTimeMillis(),
                pluginId = pluginId.ifBlank { null },
                contentType = contentType.ifBlank { null },
                payloadEncoding = payloadEncoding.ifBlank { null }
            )
            box.put(entity)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error inserting RawData entity", e)
            false
        }
    }
}
