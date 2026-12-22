package com.melonhu.indexrecord.plugin

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.sync.RootQueueSyncer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    private val initialized = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    private val circuitFailures = ConcurrentHashMap<String, Int>()
    private val lastErrors = ConcurrentHashMap<String, String>()
    private val runtimeStatuses = ConcurrentHashMap<String, PluginRuntimeStatus>()

    @Volatile
    private var hostSigningCertSha256: String = ""

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        PluginPreferencesStore.init(app)
        hostSigningCertSha256 = readSigningCertSha256(app.packageManager, app.packageName).orEmpty()
        registerPackageReceiver(app)
        refreshSync(app)
        scope.launch { refreshRuntimeStatuses() }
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
        val pm = ctx.packageManager
        val queryIntent = Intent(PluginProtocol.ACTION_PLUGIN_SERVICE)
        val services = queryIntentServicesCompat(pm, queryIntent)

        val discovered = ArrayList<InstalledPlugin>()
        val allPlatformDescriptors = ArrayList<PlatformDescriptor>()
        val seenPluginIds = HashSet<String>()

        for (resolve in services) {
            val serviceInfo = resolve.serviceInfo ?: continue
            val pkg = serviceInfo.packageName ?: continue
            if (pkg == ctx.packageName || !seenPluginIds.add(pkg)) continue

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
            val certSha256 = readSigningCertSha256(pm, pkg).orEmpty()
            val trustLevel = when {
                hostSigningCertSha256.isNotEmpty() && certSha256.equals(hostSigningCertSha256, ignoreCase = true) ->
                    PluginTrustLevel.OFFICIAL
                else -> PluginTrustLevel.LOCAL
            }
            val official = trustLevel == PluginTrustLevel.OFFICIAL
            val declaredPermissions = pkgInfo.requestedPermissions?.toList().orEmpty()
            val hasInternet = declaredPermissions.any { it == Manifest.permission.INTERNET }
            val protocolCompatible = protocolVer in PluginProtocol.MIN_SUPPORTED_PROTOCOL..PluginProtocol.MAX_SUPPORTED_PROTOCOL &&
                manifest.protocolVersion in PluginProtocol.MIN_SUPPORTED_PROTOCOL..PluginProtocol.MAX_SUPPORTED_PROTOCOL

            val targetPackages = manifest.allTargetPackages()
            val trustConfirmed = PluginPreferencesStore.isTrustConfirmed(
                manifest.pluginId, certSha256, targetPackages, official
            )
            val enabled = PluginPreferencesStore.isPluginEnabled(manifest.pluginId, defaultEnabled = official)
            val rootAuth = PluginPreferencesStore.isRootPullAuthorized(manifest.pluginId, defaultAuthorized = official)
            val failures = circuitFailures[manifest.pluginId] ?: 0
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }

            allPlatformDescriptors.addAll(manifest.platforms)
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
                    enabled = enabled,
                    rootPullAuthorized = rootAuth,
                    trustConfirmed = trustConfirmed,
                    protocolCompatible = protocolCompatible,
                    circuitOpen = failures >= PluginProtocol.CIRCUIT_BREAKER_THRESHOLD,
                    consecutiveFailures = failures,
                    lastError = lastErrors[manifest.pluginId],
                    runtimeStatus = resolveRuntimeStatus(manifest.pluginId)
                )
            )
        }

        PluginPreferencesStore.cachePlatformDescriptors(allPlatformDescriptors)
        val sorted = discovered.sortedBy { it.manifest.name.lowercase() }
        _plugins.value = sorted
        DynamicPlatformRegistry.update(sorted)
    }

    private fun resolveRuntimeStatus(pluginId: String): PluginRuntimeStatus {
        val cached = runtimeStatuses[pluginId]
        val observed = PluginPreferencesStore.getObservedScopes(pluginId)
        val observedFw = PluginPreferencesStore.getObservedFramework(pluginId).ifBlank { "LSPosed" }
        return when {
            cached != null && cached.statusSource == RuntimeStatusSource.LIVE_LSPOSED -> {
                if (cached.lsposedActive && observed.isNotEmpty()) {
                    cached.copy(activeScopes = cached.activeScopes + observed)
                } else {
                    cached
                }
            }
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
        val updated = resolveRuntimeStatus(pluginId)
        val prev = runtimeStatuses.put(pluginId, updated)
        if (changed || prev != updated) {
            _plugins.value = _plugins.value.map { plugin ->
                if (plugin.pluginId == pluginId) plugin.copy(runtimeStatus = updated) else plugin
            }
            DynamicPlatformRegistry.update(_plugins.value)
        }
    }

    suspend fun refreshRuntimeStatuses() {
        val ctx = appContext ?: return
        val currentList = _plugins.value
        var anyUnreachable = false
        for (plugin in currentList) {
            if (!plugin.protocolCompatible) continue
            val live = PluginParserClient.queryRuntimeStatus(ctx, plugin)
            if (live.reachable) {
                runtimeStatuses[plugin.pluginId] = live
            } else {
                anyUnreachable = true
            }
        }
        if (anyUnreachable && RecordSettings.rootModeEnabled.value) {
            val probed = runCatching { RootQueueSyncer.probeObservedHookDirs(ctx) }.getOrDefault(emptyMap())
            for ((pluginId, pkgs) in probed) {
                for (pkg in pkgs) {
                    PluginPreferencesStore.recordObservedScope(pluginId, pkg)
                }
            }
        }
        val refreshed = _plugins.value.map { plugin ->
            val resolved = resolveRuntimeStatus(plugin.pluginId)
            runtimeStatuses[plugin.pluginId] = resolved
            plugin.copy(runtimeStatus = resolved)
        }
        _plugins.value = refreshed
        DynamicPlatformRegistry.update(refreshed)
    }

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        val target = _plugins.value.firstOrNull { it.pluginId == pluginId } ?: return
        if (enabled) {
            // Mutual exclusion: disable other enabled plugins declaring the same platformId.
            val claimedPlatforms = target.manifest.platforms.map { it.platformId }.toSet()
            for (other in _plugins.value) {
                if (other.pluginId != pluginId && other.enabled &&
                    other.manifest.platforms.any { it.platformId in claimedPlatforms }
                ) {
                    PluginPreferencesStore.setPluginEnabled(other.pluginId, false)
                }
            }
        }
        PluginPreferencesStore.setPluginEnabled(pluginId, enabled)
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
        PluginPreferencesStore.setPluginEnabled(plugin.pluginId, true)
        refreshSync()
    }

    fun setRootPullAuthorized(pluginId: String, authorized: Boolean) {
        PluginPreferencesStore.setRootPullAuthorized(pluginId, authorized)
        refreshSync()
    }

    fun setPluginSetting(pluginId: String, key: String, value: String) {
        PluginPreferencesStore.setPluginSetting(pluginId, key, value)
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
    internal fun readSigningCertSha256(pm: PackageManager, pkg: String): String? = runCatching {
        val info = getPackageInfoCompat(pm, pkg) ?: return null
        val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        sha256ColonHex(bytes)
    }.getOrNull()

    internal fun sha256ColonHex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
}
