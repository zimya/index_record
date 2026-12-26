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
import kotlinx.coroutines.CancellationException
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Manages on-demand AIDL service bindings to plugin parser processes with
 * PFD large-payload transfer, per-batch timeouts, idle auto-unbind, and circuit breaking.
 */
object PluginParserClient {
    private const val TAG = "PluginParserClient"
    private const val MAX_BATCH_INLINE_PAYLOAD_BYTES = 64 * 1024

    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val blockingExecutor = java.util.concurrent.ThreadPoolExecutor(
        0,
        4,
        30L,
        TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(32)
    ) { r ->
        Thread(r, "plugin-parser-worker").apply { isDaemon = true }
    }
    private val connections = ConcurrentHashMap<String, ActiveConnection>()
    private val bindMutexes = ConcurrentHashMap<String, Mutex>()
    private val loadedParsers = ConcurrentHashMap<String, LoadedInProcessParser>()

    private class LoadedInProcessParser(
        val versionCode: Long,
        val sourceDir: String,
        val lastUpdateTime: Long,
        val signingCertSha256: String,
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

    private fun <T> runBlockingWithTimeout(timeoutMs: Long, block: () -> T): T {
        val future = blockingExecutor.submit<T>(block)
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw TimeoutException("Plugin IPC call timed out after ${timeoutMs}ms")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    private fun unwrapFailure(error: Throwable): Throwable =
        when (error) {
            is InvocationTargetException -> error.targetException ?: error
            else -> error
        }

    suspend fun queryRuntimeStatus(context: Context, plugin: InstalledPlugin): PluginRuntimeStatus {
        return try {
            val service = acquireService(context, plugin) ?: return PluginRuntimeStatus(reachable = false)
            val bundle = runBlockingWithTimeout(5_000L) { service.runtimeStatus }
            scheduleIdleUnbind(context, plugin.pluginId)
            if (plugin.isNativeHostApp) {
                val nativeActive = bundle?.getBoolean(PluginProtocol.KEY_NATIVE_ACTIVE, true) ?: true
                val name = bundle?.getString(PluginProtocol.KEY_LSPOSED_FRAMEWORK)?.takeIf { it.isNotBlank() } ?: "原生适配"
                val version = bundle?.getString(PluginProtocol.KEY_LSPOSED_VERSION)
                val scopes = bundle?.getStringArrayList(PluginProtocol.KEY_ACTIVE_SCOPES)?.toSet()
                    ?.takeIf { it.isNotEmpty() }
                    ?: plugin.manifest.allTargetPackages().toSet()
                return PluginRuntimeStatus(
                    nativeIntegrated = nativeActive,
                    frameworkName = name,
                    frameworkVersion = version,
                    activeScopes = scopes,
                    reachable = true,
                    statusSource = RuntimeStatusSource.NATIVE_INTEGRATION
                )
            }
            if (bundle == null) return PluginRuntimeStatus(reachable = true, statusSource = RuntimeStatusSource.LIVE_LSPOSED)
            PluginRuntimeStatus(
                lsposedActive = bundle.getBoolean(PluginProtocol.KEY_LSPOSED_ACTIVE, false),
                frameworkName = bundle.getString(PluginProtocol.KEY_LSPOSED_FRAMEWORK).orEmpty(),
                frameworkVersion = bundle.getString(PluginProtocol.KEY_LSPOSED_VERSION),
                activeScopes = bundle.getStringArrayList(PluginProtocol.KEY_ACTIVE_SCOPES)?.toSet().orEmpty(),
                reachable = true,
                statusSource = RuntimeStatusSource.LIVE_LSPOSED
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is OutOfMemoryError) throw e
            val cause = unwrapFailure(e)
            Log.w(TAG, "queryRuntimeStatus failed for ${plugin.pluginId}: ${cause.javaClass.simpleName}")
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
                runBlockingWithTimeout(PluginProtocol.PARSE_TIMEOUT_MS) {
                    service.prepareBatch(requestBundle)
                }
                scheduleIdleUnbind(context, plugin.pluginId)
                true
            } finally {
                pfds.forEach { runCatching { it.close() } }
                tempFiles.forEach { runCatching { it.delete() } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is OutOfMemoryError) throw e
            Log.w(TAG, "prepareBatch failed for ${plugin.pluginId}: ${unwrapFailure(e).javaClass.simpleName}")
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
        if (!plugin.trustConfirmed) {
            return Result.failure(SecurityException("Plugin ${plugin.pluginId} is not trusted"))
        }

        // Security boundary: ONLY official plugins sharing the host signing certificate may run
        // in-process via isolated PathClassLoader (bypassing OEM WakePathChecker/AutoStart blocks).
        // Third-party/local plugins ALWAYS run out-of-process over AIDL so their zero-permission
        // sandbox cannot inherit host app permissions (INTERNET, ObjectBox, su).
        var inProcessError: Throwable? = null
        if (plugin.trustLevel == PluginTrustLevel.OFFICIAL) {
            val inProcess = runCatching {
                runBlockingWithTimeout(PluginProtocol.PARSE_TIMEOUT_MS) {
                    parseBatchInProcess(context, plugin, items, settings)
                }
            }
            if (inProcess.isSuccess) {
                PluginDiscoveryManager.recordParseSuccess(plugin.pluginId)
                return inProcess
            }
            inProcessError = inProcess.exceptionOrNull()?.let(::unwrapFailure)
            Log.w(TAG, "In-process parse unavailable for ${plugin.pluginId}, trying AIDL service: ${inProcessError?.javaClass?.simpleName}")
        }

        val tempFiles = ArrayList<File>()
        val pfds = ArrayList<ParcelFileDescriptor>()
        return try {
            val service = acquireService(context, plugin)
                ?: throw (inProcessError
                    ?: IllegalStateException("Cannot bind plugin service ${plugin.pluginId} (check AutoStart/background restrictions)"))

            val requestBundle = buildRequestBundle(context, plugin.pluginId, items, settings, tempFiles, pfds)
            val deadline = android.os.SystemClock.elapsedRealtime() + PluginProtocol.PARSE_TIMEOUT_MS
            val responseJson = runBlockingWithTimeout(PluginProtocol.PARSE_TIMEOUT_MS) {
                val response = service.parseBatch(requestBundle)
                    ?: throw IllegalStateException("Null response from ${plugin.pluginId}")
                readResponseJson(response, deadline)
                    ?: throw IllegalStateException("Empty response payload from ${plugin.pluginId}")
            }
            scheduleIdleUnbind(context, plugin.pluginId)
            val parsed = gson.fromJson(responseJson, PluginParseBatchResponseDto::class.java)
                ?: throw IllegalStateException("Malformed response JSON from ${plugin.pluginId}")

            PluginDiscoveryManager.recordParseSuccess(plugin.pluginId)
            Result.success(parsed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is OutOfMemoryError) throw e
            val cause = unwrapFailure(e)
            Log.e(TAG, "parseBatch failed for ${plugin.pluginId}: ${cause.javaClass.simpleName}")
            unbind(context, plugin.pluginId)
            PluginDiscoveryManager.recordParseFailure(plugin.pluginId, cause.javaClass.simpleName)
            Result.failure(if (cause is Exception) cause else RuntimeException(cause))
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
        val wireItems = items.mapIndexed { index, (meta, bytes) ->
            val key = "k_${index}_${meta.rawId}"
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

    @Suppress("DEPRECATION")
    private fun loadInProcessParser(context: Context, plugin: InstalledPlugin): LoadedInProcessParser {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            android.content.pm.PackageManager.GET_SIGNATURES
        }
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(plugin.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(plugin.packageName, flags)
        }
        val actualCert = PluginDiscoveryManager.extractSigningCertSha256(pkgInfo).orEmpty()
        if (plugin.signingCertSha256.isBlank() || !actualCert.equals(plugin.signingCertSha256, ignoreCase = true)) {
            evictPlugin(plugin.pluginId)
            throw SecurityException("Plugin signing certificate mismatch for ${plugin.pluginId}")
        }
        val appInfo = pkgInfo.applicationInfo ?: pm.getApplicationInfo(plugin.packageName, 0)
        val sourceDir = appInfo.sourceDir.orEmpty()
        val lastUpdateTime = pkgInfo.lastUpdateTime
        return loadedParsers.compute(plugin.pluginId) { _, existing ->
            if (existing != null &&
                existing.versionCode == plugin.versionCode &&
                existing.sourceDir == sourceDir &&
                existing.lastUpdateTime == lastUpdateTime &&
                existing.signingCertSha256 == plugin.signingCertSha256
            ) {
                return@compute existing
            }
            // BootClassLoader parent gives ClassLoader isolation between host app and plugin APK
            // while remaining 100% read-only compliant on Android 14+ (/data/app/.../base.apk).
            val bootLoader = String::class.java.classLoader
            val loader = PathClassLoader(sourceDir, appInfo.nativeLibraryDir, bootLoader)
            val cls = loader.loadClass(plugin.serviceClassName)
            val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
            val instance = ctor.newInstance()
            val method = cls.getMethod("invokeParseBatchInProcess", String::class.java, Map::class.java)
            LoadedInProcessParser(
                versionCode = plugin.versionCode,
                sourceDir = sourceDir,
                lastUpdateTime = lastUpdateTime,
                signingCertSha256 = plugin.signingCertSha256,
                instance = instance,
                invokeMethod = method
            )
        }!!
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
        var batchInlineUsed = 0
        val wireItems = items.mapIndexed { index, (meta, bytes) ->
            val canInline = bytes.size <= PluginProtocol.MAX_INLINE_PAYLOAD_BYTES &&
                batchInlineUsed + bytes.size <= MAX_BATCH_INLINE_PAYLOAD_BYTES
            if (canInline) {
                batchInlineUsed += bytes.size
                meta.copy(
                    inlinePayloadBase64 = Base64.getEncoder().encodeToString(bytes),
                    pfdKey = null
                )
            } else {
                val key = "p_${index}_${meta.rawId}_${UUID.randomUUID()}"
                val file = File(ipcDir, "$key.bin")
                tempFiles.add(file)
                file.writeBytes(bytes)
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
    private fun readResponseJson(bundle: Bundle, deadline: Long): String? {
        val pfd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bundle.getParcelable(PluginProtocol.KEY_RESPONSE_PFD, ParcelFileDescriptor::class.java)
        } else {
            bundle.getParcelable(PluginProtocol.KEY_RESPONSE_PFD)
        }
        bundle.getString(PluginProtocol.KEY_RESPONSE_JSON)?.let {
            if (it.isNotBlank()) {
                runCatching { pfd?.close() }
                return it
            }
        }
        pfd ?: return null
        return pfd.use {
            val out = ByteArrayOutputStream()
            val poll = android.system.StructPollfd().apply {
                fd = it.fileDescriptor
                events = android.system.OsConstants.POLLIN.toShort()
            }
            val descriptors = arrayOf(poll)
            ParcelFileDescriptor.AutoCloseInputStream(it).use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                    if (remaining <= 0 || android.system.Os.poll(descriptors, remaining.toInt()) == 0) {
                        throw TimeoutException("Plugin response timed out")
                    }
                    val n = input.read(buf)
                    if (n == -1) break
                    total += n
                    if (total > PluginProtocol.MAX_SINGLE_PAYLOAD_BYTES) {
                        throw IOException("Plugin response PFD exceeds limit ($total bytes)")
                    }
                    out.write(buf, 0, n)
                }
            }
            out.toString(Charsets.UTF_8.name())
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
                    val cur = connections[plugin.pluginId]
                    if (cur?.connection === this) connections.remove(plugin.pluginId, cur)
                }

                override fun onBindingDied(name: ComponentName?) {
                    val cur = connections[plugin.pluginId]
                    if (cur?.connection === this) connections.remove(plugin.pluginId, cur)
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
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { context.applicationContext.unbindService(conn) }
                throw e
            } catch (_: Exception) {
                runCatching { context.applicationContext.unbindService(conn) }
                null
            } ?: return@withLock null

            connections[plugin.pluginId] = ActiveConnection(plugin.pluginId, service, conn)
            service
        }
    }

    private suspend fun scheduleIdleUnbind(context: Context, pluginId: String) {
        mutexFor(pluginId).withLock {
            val active = connections[pluginId] ?: return@withLock
            active.idleJob?.cancel()
            active.idleJob = scope.launch {
                delay(PluginProtocol.IDLE_UNBIND_MS)
                unbindNow(context, pluginId, active)
            }
        }
    }

    private suspend fun unbindNow(context: Context, pluginId: String, expected: ActiveConnection? = null) {
        mutexFor(pluginId).withLock {
            val cur = connections[pluginId] ?: return@withLock
            if (expected != null && cur !== expected) return@withLock
            connections.remove(pluginId, cur)
            cur.idleJob?.cancel()
            runCatching { context.applicationContext.unbindService(cur.connection) }
        }
    }

    fun unbind(context: Context, pluginId: String) {
        scope.launch {
            unbindNow(context, pluginId)
        }
    }
}
