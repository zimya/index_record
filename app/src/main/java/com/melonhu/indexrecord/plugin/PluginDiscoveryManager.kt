package com.melonhu.indexrecord.plugin

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.util.Log
import com.melonhu.indexrecord.BuildConfig
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.sync.RootQueueSyncer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discovers installed Index Record plugin APKs via Intent query, reads their
 * assets/plugin-manifest.json without starting plugin processes, audits permissions
 * and signatures, and maintains circuit-breaker & LSPosed runtime status.
 */
object PluginDiscoveryManager {
    private const val TAG = "PluginDiscoveryManager"
    private val SENSITIVE_SPECIAL_PERMISSIONS = setOf(
        Manifest.permission.INTERNET,
        "android.permission.QUERY_ALL_PACKAGES",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.PACKAGE_USAGE_STATS",
        "android.permission.ACCESS_NETWORK_STATE"
    )

    private val initialized = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val initialDiscovery = java.util.concurrent.CountDownLatch(1)

    @Volatile
    private var appContext: Context? = null

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    private val _settingsVersion = MutableStateFlow(0)
    val settingsVersion: StateFlow<Int> = _settingsVersion.asStateFlow()

    private val circuitFailures = ConcurrentHashMap<String, Int>()
    private val lastErrors = ConcurrentHashMap<String, String>()
    private val runtimeStatuses = ConcurrentHashMap<String, PluginRuntimeStatus>()

    @Volatile
    private var hostSigningCertSha256: String = ""

    fun hostSigningCertSha256(): String = hostSigningCertSha256

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        RecordSettings.init(app)
        PluginPreferencesStore.init(app)
        hostSigningCertSha256 = readSigningCertSha256(app.packageManager, app.packageName).orEmpty()
        registerPackageReceiver(app)
        scope.launch {
            try {
                refreshSync(app)
            } catch (failure: Exception) {
                Log.w(TAG, "Initial plugin discovery failed: ${failure.javaClass.simpleName}")
                return@launch
            } finally {
                initialDiscovery.countDown()
            }
            refreshRuntimeStatuses()
        }
    }

    /** Called by IO or Binder workers before the first request that needs the registry. */
    internal fun awaitDiscovery() {
        if (initialized.get()) initialDiscovery.await()
    }

    fun refresh() {
        val ctx = appContext ?: return
        scope.launch {
            refreshSync(ctx)
            refreshRuntimeStatuses()
        }
    }

    fun refreshSync(context: Context? = appContext) {
        val ctx = context ?: return
        synchronized(stateLock) {
            val previousById = _plugins.value.associateBy { it.pluginId }
            val pm = ctx.packageManager
            val queryIntent = Intent(PluginProtocol.ACTION_PLUGIN_SERVICE)
            val services = queryIntentServicesCompat(pm, queryIntent)

            val discovered = ArrayList<InstalledPlugin>()
            val seenPackages = HashSet<String>()

            for (resolve in services) {
                try {
                    val serviceInfo = resolve.serviceInfo ?: continue
                    val pkg = serviceInfo.packageName ?: continue
                    if (pkg == ctx.packageName || !seenPackages.add(pkg)) continue

                    val meta = serviceInfo.metaData
                    val protocolVer = meta?.getInt(PluginProtocol.META_PROTOCOL_VERSION, 0) ?: 0
                    val manifestAsset = meta?.getString(PluginProtocol.META_MANIFEST_ASSET)
                        ?.takeIf { it.isNotBlank() }
                        ?: PluginProtocol.DEFAULT_MANIFEST_ASSET

                    val manifestJson = try {
                        val pkgCtx = ctx.createPackageContext(pkg, 0)
                        pkgCtx.assets.open(manifestAsset).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    } catch (e: Exception) {
                        Log.w(TAG, "Cannot read manifest '$manifestAsset' from $pkg", e)
                        continue
                    }

                    val decoded = PluginManifestCodec.decodeAndValidate(manifestJson, expectedPackageName = pkg)
                    val manifest = when (decoded) {
                        is PluginManifestCodec.DecodeResult.Valid -> decoded.manifest
                        is PluginManifestCodec.DecodeResult.Invalid -> {
                            Log.w(TAG, "Invalid manifest in $pkg: ${decoded.errors.joinToString("; ")}")
                            continue
                        }
                    }

                    val pkgInfo = getPackageInfoCompat(pm, pkg) ?: continue
                    val certSha256 = extractSigningCertSha256(pkgInfo).orEmpty()
                    val trustLevel = when {
                        hostSigningCertSha256.isNotEmpty() && certSha256.equals(hostSigningCertSha256, ignoreCase = true) ->
                            PluginTrustLevel.OFFICIAL
                        else -> PluginTrustLevel.LOCAL
                    }
                    val official = trustLevel == PluginTrustLevel.OFFICIAL
                    val declaredPermissions = pkgInfo.requestedPermissions?.toList().orEmpty()
                    val sensitivePermissions = classifySensitivePermissions(pm, declaredPermissions)
                    val hasInternet = declaredPermissions.any { it == Manifest.permission.INTERNET }
                    val protocolCompatible = protocolVer in PluginProtocol.MIN_SUPPORTED_PROTOCOL..PluginProtocol.MAX_SUPPORTED_PROTOCOL &&
                        manifest.protocolVersion in PluginProtocol.MIN_SUPPORTED_PROTOCOL..PluginProtocol.MAX_SUPPORTED_PROTOCOL &&
                        manifest.minHostVersionCode <= BuildConfig.VERSION_CODE

                    val targetPackages = manifest.allTargetPackages()
                    val isNativeHostApp = manifest.capabilities.resolvedIntegrationMode == IntegrationMode.NATIVE_HOST_APP
                    val trustConfirmed = if (isNativeHostApp) {
                        true
                    } else {
                        PluginPreferencesStore.isTrustConfirmed(
                            manifest.pluginId, certSha256, targetPackages, official
                        )
                    }
                    val enabled = PluginPreferencesStore.isPluginEnabled(
                        manifest.pluginId,
                        defaultEnabled = official || isNativeHostApp
                    )
                    val rootAuth = PluginPreferencesStore.isRootPullAuthorized(
                        manifest.pluginId,
                        defaultAuthorized = official || RecordSettings.rootModeEnabled.value
                    )
                    val failures = circuitFailures[manifest.pluginId] ?: 0
                    val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        pkgInfo.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        pkgInfo.versionCode.toLong()
                    }

                    discovered.add(
                        InstalledPlugin(
                            pluginId = manifest.pluginId,
                            packageName = pkg,
                            serviceClassName = serviceInfo.name,
                            versionName = pkgInfo.versionName.orEmpty(),
                            versionCode = versionCode,
                            signingCertSha256 = certSha256,
                            trustLevel = trustLevel,
                            manifest = manifest,
                            declaredPermissions = declaredPermissions,
                            hasInternetPermission = hasInternet,
                            sensitivePermissions = sensitivePermissions,
                            enabled = enabled,
                            rootPullAuthorized = rootAuth,
                            trustConfirmed = trustConfirmed,
                            protocolCompatible = protocolCompatible,
                            circuitOpen = failures >= PluginProtocol.CIRCUIT_BREAKER_THRESHOLD,
                            consecutiveFailures = failures,
                            lastError = lastErrors[manifest.pluginId],
                            runtimeStatus = resolveRuntimeStatus(
                                pluginId = manifest.pluginId,
                                isNativeHostApp = isNativeHostApp,
                                declaredTargets = targetPackages.toSet()
                            )
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Skipping malformed plugin service ${resolve.serviceInfo?.packageName}", e)
                }
            }

            val currentIds = discovered.mapTo(HashSet()) { it.pluginId }
            for ((oldId, oldPlugin) in previousById) {
                val nowPlugin = discovered.firstOrNull { it.pluginId == oldId }
                if (nowPlugin == null) {
                    // Plugin uninstalled: purge runtime caches, ClassLoader, Binder & stale observed scopes.
                    circuitFailures.remove(oldId)
                    lastErrors.remove(oldId)
                    runtimeStatuses.remove(oldId)
                    PluginPreferencesStore.clearObservedState(oldId)
                    PluginParserClient.evictPlugin(oldId)
                    PluginParserClient.unbind(ctx, oldId)
                } else if (nowPlugin.versionCode != oldPlugin.versionCode ||
                    nowPlugin.signingCertSha256 != oldPlugin.signingCertSha256 ||
                    (!nowPlugin.enabled && oldPlugin.enabled)
                ) {
                    PluginParserClient.evictPlugin(oldId)
                    PluginParserClient.unbind(ctx, oldId)
                }
            }

            // Only cache PlatformDescriptors from active (enabled + trusted + compatible) plugins,
            // ordered with official/non-native plugins first so shared platformIds keep primary defaultPackage.
            val activeDescriptors = discovered
                .filter { it.enabled && it.trustConfirmed && it.protocolCompatible }
                .sortedWith(
                    compareBy<InstalledPlugin>(
                        { it.trustLevel != PluginTrustLevel.OFFICIAL },
                        { it.manifest.capabilities.requiresNativeHook },
                        { it.pluginId }
                    )
                )
                .flatMap { it.manifest.platforms }
            PluginPreferencesStore.cachePlatformDescriptors(activeDescriptors)

            val sorted = discovered.sortedBy { it.manifest.name.lowercase() }
            _plugins.value = sorted
            DynamicPlatformRegistry.update(sorted)
        }
    }

    private fun resolveRuntimeStatus(
        pluginId: String,
        isNativeHostApp: Boolean = false,
        declaredTargets: Set<String> = emptySet()
    ): PluginRuntimeStatus {
        val cached = runtimeStatuses[pluginId]
        if (isNativeHostApp) {
            if (cached != null && cached.statusSource == RuntimeStatusSource.NATIVE_INTEGRATION && cached.reachable) {
                return cached
            }
            val observed = PluginPreferencesStore.getObservedScopes(pluginId)
            return PluginRuntimeStatus(
                nativeIntegrated = true,
                frameworkName = cached?.frameworkName?.ifBlank { "原生适配" } ?: "原生适配",
                frameworkVersion = cached?.frameworkVersion,
                activeScopes = (declaredTargets + observed).ifEmpty { setOf(pluginId) },
                reachable = cached?.reachable ?: false,
                statusSource = RuntimeStatusSource.NATIVE_INTEGRATION
            )
        }
        val observed = PluginPreferencesStore.getObservedScopes(pluginId)
        val observedFw = PluginPreferencesStore.getObservedFramework(pluginId).ifBlank { "LSPosed" }
        return when {
            // LIVE_LSPOSED is authoritative: never union stale observed scopes that user unchecked.
            cached != null && cached.statusSource == RuntimeStatusSource.LIVE_LSPOSED -> cached
            observed.isNotEmpty() -> PluginRuntimeStatus(
                lsposedActive = true,
                frameworkName = observedFw,
                activeScopes = observed,
                reachable = true,
                statusSource = RuntimeStatusSource.HOOK_HEARTBEAT
            )
            else -> cached ?: PluginRuntimeStatus()
        }
    }

    fun recordObservedScope(pluginId: String, targetPackage: String, frameworkName: String? = null) {
        if (pluginId.isBlank() || targetPackage.isBlank()) return
        val changed = PluginPreferencesStore.recordObservedScope(pluginId, targetPackage, frameworkName)
        synchronized(stateLock) {
            val existing = _plugins.value.firstOrNull { it.pluginId == pluginId }
            val updated = resolveRuntimeStatus(
                pluginId = pluginId,
                isNativeHostApp = existing?.isNativeHostApp == true,
                declaredTargets = existing?.manifest?.allTargetPackages()?.toSet().orEmpty()
            )
            val prev = runtimeStatuses.put(pluginId, updated)
            if (changed || prev != updated) {
                _plugins.update { list ->
                    list.map { plugin ->
                        if (plugin.pluginId == pluginId) plugin.copy(runtimeStatus = updated) else plugin
                    }
                }
                DynamicPlatformRegistry.update(_plugins.value)
            }
        }
    }

    suspend fun refreshRuntimeStatuses() {
        val ctx = appContext ?: return
        val currentList = _plugins.value
        var anyUnreachableXposed = false
        for (plugin in currentList) {
            if (!plugin.protocolCompatible || !plugin.enabled || !plugin.trustConfirmed) continue
            val live = PluginParserClient.queryRuntimeStatus(ctx, plugin)
            if (_plugins.value.none { it.pluginId == plugin.pluginId }) continue
            if (live.reachable) {
                runtimeStatuses[plugin.pluginId] = live
                if (!plugin.isNativeHostApp) {
                    // Reconcile persisted observed scopes with authoritative live LSPosed state.
                    PluginPreferencesStore.replaceObservedScopes(
                        plugin.pluginId,
                        if (live.lsposedActive) live.activeScopes else emptySet(),
                        live.frameworkName
                    )
                }
            } else if (!plugin.isNativeHostApp) {
                anyUnreachableXposed = true
            }
        }
        if (anyUnreachableXposed && RecordSettings.rootModeEnabled.value) {
            val probed = runCatching { RootQueueSyncer.probeObservedHookDirs(ctx) }.getOrDefault(emptyMap())
            for ((pluginId, pkgs) in probed) {
                for (pkg in pkgs) {
                    PluginPreferencesStore.recordObservedScope(pluginId, pkg)
                }
            }
        }
        synchronized(stateLock) {
            val refreshed = _plugins.value.map { plugin ->
                val resolved = resolveRuntimeStatus(
                    pluginId = plugin.pluginId,
                    isNativeHostApp = plugin.isNativeHostApp,
                    declaredTargets = plugin.manifest.allTargetPackages().toSet()
                )
                runtimeStatuses[plugin.pluginId] = resolved
                plugin.copy(runtimeStatus = resolved)
            }
            _plugins.value = refreshed
            DynamicPlatformRegistry.update(refreshed)
        }
    }

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        val ctx = appContext
        synchronized(stateLock) {
            val target = _plugins.value.firstOrNull { it.pluginId == pluginId } ?: return
            if (enabled) {
                // Mutual exclusion ONLY when targetPackages overlap, so disjoint plugins sharing a
                // platformId (e.g. bilibili + piliplus) can coexist cleanly.
                val claimedPackages = target.manifest.allTargetPackages().toSet()
                for (other in _plugins.value) {
                    if (other.pluginId != pluginId && other.enabled &&
                        other.manifest.allTargetPackages().any { it in claimedPackages }
                    ) {
                        PluginPreferencesStore.setPluginEnabled(other.pluginId, false)
                        PluginParserClient.evictPlugin(other.pluginId)
                        if (ctx != null) PluginParserClient.unbind(ctx, other.pluginId)
                    }
                }
            } else {
                PluginParserClient.evictPlugin(pluginId)
                if (ctx != null) PluginParserClient.unbind(ctx, pluginId)
            }
            PluginPreferencesStore.setPluginEnabled(pluginId, enabled)
        }
        refreshSync()
    }

    fun confirmPluginTrust(pluginId: String, allowRootPull: Boolean) {
        val plugin = _plugins.value.firstOrNull { it.pluginId == pluginId } ?: return
        PluginPreferencesStore.confirmTrust(
            plugin.pluginId,
            plugin.signingCertSha256,
            plugin.manifest.allTargetPackages()
        )
        PluginPreferencesStore.setRootPullAuthorized(plugin.pluginId, allowRootPull)
        setPluginEnabled(plugin.pluginId, true)
    }

    fun setRootPullAuthorized(pluginId: String, authorized: Boolean) {
        PluginPreferencesStore.setRootPullAuthorized(pluginId, authorized)
        refreshSync()
    }

    fun setPluginSetting(pluginId: String, key: String, value: String) {
        PluginPreferencesStore.setPluginSetting(pluginId, key, value)
        _settingsVersion.value++
        refreshSync()
    }

    fun recordParseSuccess(pluginId: String) {
        val hadFailures = circuitFailures.remove(pluginId) != null
        val hadError = lastErrors.remove(pluginId) != null
        if (hadFailures || hadError) refreshSync()
    }

    fun recordParseFailure(pluginId: String, errorMessage: String) {
        val next = (circuitFailures[pluginId] ?: 0) + 1
        circuitFailures[pluginId] = next
        lastErrors[pluginId] = errorMessage
        refreshSync()
    }

    fun resetCircuitBreaker(pluginId: String) {
        circuitFailures.remove(pluginId)
        lastErrors.remove(pluginId)
        refreshSync()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerPackageReceiver(context: Context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                refresh()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    internal fun classifySensitivePermissions(pm: PackageManager, declaredPermissions: List<String>): List<String> {
        if (declaredPermissions.isEmpty()) return emptyList()
        val flagged = ArrayList<String>()
        for (perm in declaredPermissions) {
            if (perm in SENSITIVE_SPECIAL_PERMISSIONS) {
                flagged.add(perm)
                continue
            }
            val info = runCatching { pm.getPermissionInfo(perm, 0) }.getOrNull()
            if (info != null) {
                val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.protection
                } else {
                    @Suppress("DEPRECATION")
                    info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.protectionFlags
                } else {
                    @Suppress("DEPRECATION")
                    info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE.inv()
                }
                if (base == PermissionInfo.PROTECTION_DANGEROUS ||
                    (flags and PermissionInfo.PROTECTION_FLAG_APPOP) != 0
                ) {
                    flagged.add(perm)
                }
            }
        }
        return flagged.distinct()
    }

    @Suppress("DEPRECATION")
    private fun queryIntentServicesCompat(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
        } else {
            pm.queryIntentServices(intent, PackageManager.GET_META_DATA)
        }

    @Suppress("DEPRECATION")
    private fun getPackageInfoCompat(pm: PackageManager, pkg: String): PackageInfo? = runCatching {
        val flags = PackageManager.GET_PERMISSIONS or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(pkg, flags)
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    internal fun extractSigningCertSha256(info: PackageInfo): String? = runCatching {
        val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        sha256ColonHex(bytes)
    }.getOrNull()

    @Suppress("DEPRECATION")
    internal fun readSigningCertSha256(pm: PackageManager, pkg: String): String? =
        getPackageInfoCompat(pm, pkg)?.let(::extractSigningCertSha256)

    internal fun sha256ColonHex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
}
