package com.melonhu.indexrecord.plugin

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.gson.Gson
import com.melonhu.indexrecord.plugin.ipc.IPluginParserService
import dalvik.system.PathClassLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileInputStream
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages on-demand AIDL service bindings to plugin parser processes with
 * PFD large-payload transfer, per-batch timeouts, idle auto-unbind, and circuit breaking.
 */
object PluginParserClient {
    private const val TAG = "PluginParserClient"

    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connections = ConcurrentHashMap<String, ActiveConnection>()
    private val bindMutexes = ConcurrentHashMap<String, Mutex>()
    private val loadedParsers = ConcurrentHashMap<String, LoadedInProcessParser>()

    private class LoadedInProcessParser(
        val versionCode: Long,
        val instance: Any,
        val invokeMethod: java.lang.reflect.Method
    )

    private class ActiveConnection(
        val pluginId: String,
        val service: IPluginParserService,
        val connection: ServiceConnection,
        var idleJob: Job? = null
    )

    private fun mutexFor(pluginId: String): Mutex =
        bindMutexes.computeIfAbsent(pluginId) { Mutex() }

    suspend fun queryRuntimeStatus(context: Context, plugin: InstalledPlugin): PluginRuntimeStatus {
        return try {
            val service = acquireService(context, plugin) ?: return PluginRuntimeStatus(reachable = false)
            val bundle = withTimeout(5_000L) { service.runtimeStatus }
            scheduleIdleUnbind(context, plugin.pluginId)
            if (bundle == null) return PluginRuntimeStatus(reachable = true, statusSource = RuntimeStatusSource.LIVE_LSPOSED)
            PluginRuntimeStatus(
                lsposedActive = bundle.getBoolean(PluginProtocol.KEY_LSPOSED_ACTIVE, false),
                frameworkName = bundle.getString(PluginProtocol.KEY_LSPOSED_FRAMEWORK).orEmpty(),
                frameworkVersion = bundle.getString(PluginProtocol.KEY_LSPOSED_VERSION),
                activeScopes = bundle.getStringArrayList(PluginProtocol.KEY_ACTIVE_SCOPES)?.toSet().orEmpty(),
                reachable = true,
                statusSource = RuntimeStatusSource.LIVE_LSPOSED
            )
        } catch (e: Exception) {
            Log.w(TAG, "queryRuntimeStatus failed for ${plugin.pluginId}: ${e.message}")
            unbind(context, plugin.pluginId)
            PluginRuntimeStatus(reachable = false)
        }
    }

    suspend fun prepareBatch(
        context: Context,
        plugin: InstalledPlugin,
        items: List<Pair<PluginRawItemDto, ByteArray>>,
        settings: Map<String, String>
    ): Boolean {
        if (plugin.circuitOpen) return false
        return try {
            val service = acquireService(context, plugin) ?: return false
            val tempFiles = ArrayList<File>()
            val pfds = ArrayList<ParcelFileDescriptor>()
            try {
                val requestBundle = buildRequestBundle(context, plugin.pluginId, items, settings, tempFiles, pfds)
                withTimeout(PluginProtocol.PARSE_TIMEOUT_MS) {
                    service.prepareBatch(requestBundle)
                }
                scheduleIdleUnbind(context, plugin.pluginId)
                true
            } finally {
                pfds.forEach { runCatching { it.close() } }
                tempFiles.forEach { runCatching { it.delete() } }
            }
        } catch (e: Exception) {
            Log.w(TAG, "prepareBatch failed for ${plugin.pluginId}", e)
            unbind(context, plugin.pluginId)
            false
        }
    }

    suspend fun parseBatch(
        context: Context,
        plugin: InstalledPlugin,
        items: List<Pair<PluginRawItemDto, ByteArray>>,
        settings: Map<String, String>
    ): Result<PluginParseBatchResponseDto> {
        if (plugin.circuitOpen) {
            return Result.failure(IllegalStateException("Plugin ${plugin.pluginId} circuit breaker is open"))
        }
        // Prefer isolated PathClassLoader over /data/app/.../base.apk so OEM WakePathChecker
        // (MIUI/HyperOS/ColorOS AutoStart restrictions) never blocks plugin parsing, and fall back
        // to out-of-process AIDL bindService if in-process entrypoint is absent.
        val inProcess = runCatching {
            withTimeout(PluginProtocol.PARSE_TIMEOUT_MS) {
                parseBatchInProcess(context, plugin, items, settings)
            }
        }
        if (inProcess.isSuccess) {
            PluginDiscoveryManager.recordParseSuccess(plugin.pluginId)
            return inProcess
        }
        Log.w(TAG, "In-process parse unavailable for ${plugin.pluginId}, trying AIDL service: ${inProcess.exceptionOrNull()?.message}")

        val tempFiles = ArrayList<File>()
        val pfds = ArrayList<ParcelFileDescriptor>()
        return try {
            val service = acquireService(context, plugin)
                ?: throw (inProcess.exceptionOrNull()
                    ?: IllegalStateException("Cannot bind plugin service ${plugin.pluginId}"))

            val requestBundle = buildRequestBundle(context, plugin.pluginId, items, settings, tempFiles, pfds)
            val responseBundle = withTimeout(PluginProtocol.PARSE_TIMEOUT_MS) {
                service.parseBatch(requestBundle)
            } ?: throw IllegalStateException("Null response from ${plugin.pluginId}")

            scheduleIdleUnbind(context, plugin.pluginId)
            val responseJson = readResponseJson(responseBundle)
                ?: throw IllegalStateException("Empty response payload from ${plugin.pluginId}")
            val parsed = gson.fromJson(responseJson, PluginParseBatchResponseDto::class.java)
                ?: throw IllegalStateException("Malformed response JSON from ${plugin.pluginId}")

            PluginDiscoveryManager.recordParseSuccess(plugin.pluginId)
            Result.success(parsed)
        } catch (e: Exception) {
            Log.e(TAG, "parseBatch failed for ${plugin.pluginId}", e)
            unbind(context, plugin.pluginId)
            PluginDiscoveryManager.recordParseFailure(plugin.pluginId, e.message ?: e.javaClass.simpleName)
            Result.failure(e)
        } finally {
            pfds.forEach { runCatching { it.close() } }
            tempFiles.forEach { runCatching { it.delete() } }
        }
    }

    private fun parseBatchInProcess(
        context: Context,
        plugin: InstalledPlugin,
        items: List<Pair<PluginRawItemDto, ByteArray>>,
        settings: Map<String, String>
    ): PluginParseBatchResponseDto {
        val loaded = loadInProcessParser(context, plugin)
        val payloadMap = HashMap<String, ByteArray>(items.size)
        val wireItems = items.map { (meta, bytes) ->
            val key = "k_${meta.rawId}"
            payloadMap[key] = bytes
            meta.copy(inlinePayloadBase64 = null, pfdKey = key)
        }
        val reqJson = gson.toJson(
            PluginParseBatchRequestDto(
                protocolVersion = PluginProtocol.PROTOCOL_VERSION,
                pluginId = plugin.pluginId,
                settings = settings,
                items = wireItems
            )
        )
        val respJson = loaded.invokeMethod.invoke(loaded.instance, reqJson, payloadMap) as? String
            ?: throw IllegalStateException("Null in-process response from ${plugin.pluginId}")
        return gson.fromJson(respJson, PluginParseBatchResponseDto::class.java)
            ?: throw IllegalStateException("Malformed in-process JSON from ${plugin.pluginId}")
    }

    private fun loadInProcessParser(context: Context, plugin: InstalledPlugin): LoadedInProcessParser {
        val existing = loadedParsers[plugin.pluginId]
        if (existing != null && existing.versionCode == plugin.versionCode) {
            return existing
        }
        val appInfo = context.packageManager.getApplicationInfo(plugin.packageName, 0)
        // BootClassLoader parent gives full ClassLoader isolation between host app and plugin APK
        // while remaining 100% read-only compliant on Android 14+ (/data/app/.../base.apk).
        val bootLoader = String::class.java.classLoader
        val loader = PathClassLoader(appInfo.sourceDir, appInfo.nativeLibraryDir, bootLoader)
        val cls = loader.loadClass(plugin.serviceClassName)
        val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
        val instance = ctor.newInstance()
        val method = cls.getMethod("invokeParseBatchInProcess", String::class.java, Map::class.java)
        return LoadedInProcessParser(plugin.versionCode, instance, method).also {
            loadedParsers[plugin.pluginId] = it
        }
    }

    fun evictPlugin(pluginId: String) {
        loadedParsers.remove(pluginId)
    }

    private fun buildRequestBundle(
        context: Context,
        pluginId: String,
        items: List<Pair<PluginRawItemDto, ByteArray>>,
        settings: Map<String, String>,
        tempFiles: MutableList<File>,
        pfds: MutableList<ParcelFileDescriptor>
    ): Bundle {
        val pfdBundle = Bundle()
        val ipcDir = File(context.cacheDir, "plugin_ipc_tmp").apply { mkdirs() }
        val wireItems = items.map { (meta, bytes) ->
            if (bytes.size <= PluginProtocol.MAX_INLINE_PAYLOAD_BYTES) {
                meta.copy(
                    inlinePayloadBase64 = Base64.getEncoder().encodeToString(bytes),
                    pfdKey = null
                )
            } else {
                val key = "p_${meta.rawId}_${UUID.randomUUID()}"
                val file = File(ipcDir, "$key.bin")
                file.writeBytes(bytes)
                tempFiles.add(file)
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                pfds.add(pfd)
                pfdBundle.putParcelable(key, pfd)
                meta.copy(inlinePayloadBase64 = null, pfdKey = key)
            }
        }
        val requestDto = PluginParseBatchRequestDto(
            protocolVersion = PluginProtocol.PROTOCOL_VERSION,
            pluginId = pluginId,
            settings = settings,
            items = wireItems
        )
        return Bundle().apply {
            putInt(PluginProtocol.KEY_PROTOCOL_VERSION, PluginProtocol.PROTOCOL_VERSION)
            putString(PluginProtocol.KEY_REQUEST_JSON, gson.toJson(requestDto))
            if (!pfdBundle.isEmpty) {
                putBundle(PluginProtocol.KEY_PAYLOAD_PFDS, pfdBundle)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readResponseJson(bundle: Bundle): String? {
        bundle.getString(PluginProtocol.KEY_RESPONSE_JSON)?.let { if (it.isNotBlank()) return it }
        val pfd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bundle.getParcelable(PluginProtocol.KEY_RESPONSE_PFD, ParcelFileDescriptor::class.java)
        } else {
            bundle.getParcelable(PluginProtocol.KEY_RESPONSE_PFD)
        } ?: return null
        return pfd.use {
            FileInputStream(it.fileDescriptor).bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readText()
            }
        }
    }

    private suspend fun acquireService(context: Context, plugin: InstalledPlugin): IPluginParserService? {
        return mutexFor(plugin.pluginId).withLock {
            val existing = connections[plugin.pluginId]
            if (existing != null && existing.service.asBinder().isBinderAlive) {
                existing.idleJob?.cancel()
                return@withLock existing.service
            }
            if (existing != null) {
                runCatching { context.applicationContext.unbindService(existing.connection) }
                connections.remove(plugin.pluginId)
            }

            val deferred = CompletableDeferred<IPluginParserService?>()
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    val iface = binder?.let { IPluginParserService.Stub.asInterface(it) }
                    if (!deferred.isCompleted) deferred.complete(iface)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    connections.remove(plugin.pluginId)
                }

                override fun onBindingDied(name: ComponentName?) {
                    connections.remove(plugin.pluginId)
                    if (!deferred.isCompleted) deferred.complete(null)
                }
            }

            val intent = Intent(PluginProtocol.ACTION_PLUGIN_SERVICE).apply {
                component = ComponentName(plugin.packageName, plugin.serviceClassName)
            }
            val bound = runCatching {
                context.applicationContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (!bound) {
                runCatching { context.applicationContext.unbindService(conn) }
                return@withLock null
            }

            val service = try {
                withTimeout(5_000L) { deferred.await() }
            } catch (_: Exception) {
                runCatching { context.applicationContext.unbindService(conn) }
                null
            } ?: return@withLock null

            connections[plugin.pluginId] = ActiveConnection(plugin.pluginId, service, conn)
            service
        }
    }

    private fun scheduleIdleUnbind(context: Context, pluginId: String) {
        val active = connections[pluginId] ?: return
        active.idleJob?.cancel()
        active.idleJob = scope.launch {
            delay(PluginProtocol.IDLE_UNBIND_MS)
            unbind(context, pluginId)
        }
    }

    fun unbind(context: Context, pluginId: String) {
        val active = connections.remove(pluginId) ?: return
        active.idleJob?.cancel()
        runCatching { context.applicationContext.unbindService(active.connection) }
    }
}
