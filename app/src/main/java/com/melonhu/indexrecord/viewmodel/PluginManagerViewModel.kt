package com.melonhu.indexrecord.viewmodel

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.melonhu.indexrecord.BuildConfig
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import com.melonhu.indexrecord.plugin.PluginPreferencesStore
import com.melonhu.indexrecord.plugin.PluginProtocol
import com.melonhu.indexrecord.plugin.PluginRepoClient
import com.melonhu.indexrecord.plugin.PluginRepoSource
import com.melonhu.indexrecord.plugin.RemotePluginEntry
import com.melonhu.indexrecord.settings.LocaleHelper
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.sync.HomeSyncCoordinator
import com.melonhu.indexrecord.sync.RootQueueSyncer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class BrowseFilter {
    ALL,
    RECOMMENDED,
    OFFICIAL,
    COMMUNITY
}

enum class PluginInstallPhase {
    DOWNLOADING,
    VERIFYING,
    INSTALLING
}

data class PluginDownloadState(
    val pluginId: String,
    val sourceId: String = "",
    val progress: Int? = 0,
    val phase: PluginInstallPhase = PluginInstallPhase.DOWNLOADING,
    val error: String? = null
)

data class PendingSystemInstall(
    val pluginName: String,
    val apkFile: File
)

class PluginManagerViewModel(application: Application) : AndroidViewModel(application) {
    val installedPlugins: StateFlow<List<InstalledPlugin>> = PluginDiscoveryManager.plugins

    private val _repoSources = MutableStateFlow(PluginPreferencesStore.getRepoSources())
    val repoSources: StateFlow<List<PluginRepoSource>> = _repoSources.asStateFlow()

    private val _catalogPlugins = MutableStateFlow<List<PluginRepoClient.CatalogPlugin>>(emptyList())
    val catalogPlugins: StateFlow<List<PluginRepoClient.CatalogPlugin>> = _catalogPlugins.asStateFlow()

    private val _isLoadingCatalog = MutableStateFlow(false)
    val isLoadingCatalog: StateFlow<Boolean> = _isLoadingCatalog.asStateFlow()

    private val _isRefreshingInstalled = MutableStateFlow(false)
    val isRefreshingInstalled: StateFlow<Boolean> = _isRefreshingInstalled.asStateFlow()

    private val _catalogErrors = MutableStateFlow<List<String>>(emptyList())
    val catalogErrors: StateFlow<List<String>> = _catalogErrors.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _browseFilter = MutableStateFlow(BrowseFilter.ALL)
    val browseFilter: StateFlow<BrowseFilter> = _browseFilter.asStateFlow()

    private val _downloadState = MutableStateFlow<PluginDownloadState?>(null)
    val downloadState: StateFlow<PluginDownloadState?> = _downloadState.asStateFlow()

    private val _sideloadPreview = MutableStateFlow<PluginRepoClient.SideloadPreview?>(null)
    val sideloadPreview: StateFlow<PluginRepoClient.SideloadPreview?> = _sideloadPreview.asStateFlow()

    private val _pendingSystemInstall = MutableStateFlow<PendingSystemInstall?>(null)
    val pendingSystemInstall: StateFlow<PendingSystemInstall?> = _pendingSystemInstall.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _installedTargetPackages = MutableStateFlow<Set<String>>(emptySet())
    val installedTargetPackages: StateFlow<Set<String>> = _installedTargetPackages.asStateFlow()

    init {
        PluginDiscoveryManager.init(application)
        PluginRepoClient.cleanupStaleSideloadApks(application)
        refreshInstalled()
        viewModelScope.launch {
            PluginDiscoveryManager.plugins.collect {
                refreshInstalledTargets()
            }
        }
    }

    fun refreshInstalled() {
        if (_isRefreshingInstalled.value) return
        _isRefreshingInstalled.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                PluginDiscoveryManager.refreshSync(getApplication())
                PluginDiscoveryManager.refreshRuntimeStatuses()
                _installedTargetPackages.value = resolveInstalledTargetPackages()
            } finally {
                _isRefreshingInstalled.value = false
            }
        }
    }

    private fun refreshInstalledTargets() {
        viewModelScope.launch(Dispatchers.IO) {
            _installedTargetPackages.value = resolveInstalledTargetPackages()
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveInstalledTargetPackages(): Set<String> {
        val app = getApplication<Application>()
        val pm = app.packageManager
        val installed = runCatching {
            pm.getInstalledPackages(0).mapTo(HashSet()) { it.packageName }
        }.getOrDefault(HashSet())

        val candidates = LinkedHashSet<String>()
        PluginDiscoveryManager.plugins.value.forEach { plugin ->
            candidates.addAll(plugin.manifest.allTargetPackages())
            installed.addAll(plugin.runtimeStatus.activeScopes)
        }
        _catalogPlugins.value.forEach { item ->
            candidates.addAll(item.entry.targetPackages)
        }
        candidates.addAll(DynamicPlatformRegistry.current.activeTargetPackages)

        for (pkg in candidates) {
            if (pkg in installed || !PluginProtocol.SAFE_PACKAGE_REGEX.matches(pkg)) continue
            val existsDirect = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    pm.getPackageInfo(pkg, 0)
                }
                true
            }.getOrElse {
                pm.getLaunchIntentForPackage(pkg) != null
            }
            if (existsDirect) installed.add(pkg)
        }

        if (RecordSettings.rootModeEnabled.value) {
            val missing = candidates.filter { it !in installed }
            if (missing.isNotEmpty()) {
                installed.addAll(RootQueueSyncer.probeInstalledPackages(app, missing))
            }
        }
        return installed
    }

    fun refreshCatalog() {
        if (_isLoadingCatalog.value) return
        _isLoadingCatalog.value = true
        _catalogErrors.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                PluginDiscoveryManager.refreshSync(getApplication())
                val (items, errors) = PluginRepoClient.fetchAllEnabledRepos(_repoSources.value)
                _catalogPlugins.value = items
                _catalogErrors.value = errors
                _installedTargetPackages.value = resolveInstalledTargetPackages()
            } finally {
                _isLoadingCatalog.value = false
            }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setBrowseFilter(filter: BrowseFilter) {
        _browseFilter.value = filter
    }

    fun confirmPluginTrust(pluginId: String, allowRootPull: Boolean) {
        PluginDiscoveryManager.confirmPluginTrust(pluginId, allowRootPull)
    }

    fun setRootPullAuthorized(pluginId: String, authorized: Boolean) {
        PluginDiscoveryManager.setRootPullAuthorized(pluginId, authorized)
    }

    fun setPluginSetting(pluginId: String, key: String, value: String) {
        PluginDiscoveryManager.setPluginSetting(pluginId, key, value)
    }

    fun resetCircuitBreaker(pluginId: String) {
        PluginDiscoveryManager.resetCircuitBreaker(pluginId)
    }

    private fun str(@StringRes resId: Int, vararg args: Any): String =
        LocaleHelper.applyLanguage(getApplication()).getString(resId, *args)

    fun syncSinglePlugin(plugin: InstalledPlugin) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val targets = plugin.manifest.allTargetPackages()
            if (RecordSettings.rootModeEnabled.value && plugin.rootPullAuthorized && plugin.manifest.capabilities.rootPullSupported) {
                val rootResult = RootQueueSyncer.syncAll(app, ObjectBox.store)
                DataProcessor.requestProcessing(retryRetained = true)
                _message.value = when (rootResult) {
                    is RootQueueSyncer.SyncResult.Success ->
                        str(R.string.plugin_msg_root_sync_done, plugin.manifest.name, rootResult.pulled)
                    is RootQueueSyncer.SyncResult.RootUnavailable -> {
                        if (targets.isNotEmpty()) HomeSyncCoordinator(app, viewModelScope).sendSyncBroadcast(targets)
                        str(R.string.plugin_msg_root_sync_fallback, plugin.manifest.name)
                    }
                }
            } else {
                if (targets.isNotEmpty()) {
                    HomeSyncCoordinator(app, viewModelScope).sendSyncBroadcast(targets)
                }
                DataProcessor.requestProcessing(retryRetained = true)
                _message.value = str(R.string.plugin_msg_broadcast_sent, plugin.manifest.name)
            }
        }
    }

    fun installRemotePlugin(item: PluginRepoClient.CatalogPlugin, useProxy: Boolean = false) {
        val entry = item.entry
        if (_downloadState.value != null) return
        if (entry.minHostVersionCode > BuildConfig.VERSION_CODE) {
            _message.value = str(R.string.plugin_msg_host_upgrade_required, entry.name)
            return
        }
        val apk = PluginRepoClient.selectBestApk(entry.latestVersion.apks)
        if (apk == null || apk.downloadUrl.isBlank()) {
            _message.value = str(R.string.plugin_msg_no_compatible_apk)
            return
        }
        _downloadState.value = PluginDownloadState(
            pluginId = entry.pluginId,
            sourceId = item.source.id,
            progress = 0,
            phase = PluginInstallPhase.DOWNLOADING
        )
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val app = getApplication<Application>()
                val verified = PluginRepoClient.downloadAndVerifyApk(
                    context = app,
                    pluginId = entry.pluginId,
                    apk = apk,
                    expectedSigningCertSha256 = entry.latestVersion.signingCertSha256,
                    useProxy = useProxy,
                    onProgress = { pct ->
                        _downloadState.value = PluginDownloadState(
                            pluginId = entry.pluginId,
                            sourceId = item.source.id,
                            progress = pct,
                            phase = PluginInstallPhase.DOWNLOADING
                        )
                    },
                    onVerifying = {
                        _downloadState.value = PluginDownloadState(
                            pluginId = entry.pluginId,
                            sourceId = item.source.id,
                            progress = null,
                            phase = PluginInstallPhase.VERIFYING
                        )
                    }
                )
                if (RecordSettings.rootModeEnabled.value) {
                    _downloadState.value = PluginDownloadState(
                        pluginId = entry.pluginId,
                        sourceId = item.source.id,
                        progress = null,
                        phase = PluginInstallPhase.INSTALLING
                    )
                    val ok = PluginRepoClient.installSilentlyWithRoot(verified.apkFile)
                    withContext(Dispatchers.Main) {
                        _downloadState.value = null
                        if (ok) {
                            _message.value = str(R.string.plugin_msg_root_install_done, entry.name)
                            refreshInstalled()
                        } else {
                            launchSystemInstallerWithPermissionCheck(entry.name, verified.apkFile)
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        _downloadState.value = null
                        launchSystemInstallerWithPermissionCheck(entry.name, verified.apkFile)
                    }
                }
            } catch (e: Exception) {
                _downloadState.value = null
                _message.value = str(R.string.plugin_msg_download_verify_failed, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun launchSystemInstallerWithPermissionCheck(pluginName: String, apkFile: File) {
        val app = getApplication<Application>()
        if (!app.packageManager.canRequestPackageInstalls()) {
            _pendingSystemInstall.value = PendingSystemInstall(pluginName, apkFile)
            return
        }
        launchSystemInstallerInternal(apkFile)
    }

    private fun launchSystemInstallerInternal(apkFile: File) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            PluginRepoClient.launchSystemInstaller(
                context = app,
                apkFile = apkFile,
                onSessionError = { errMsg ->
                    _message.value = str(R.string.plugin_msg_system_install_failed, errMsg)
                }
            ).onFailure { err ->
                _message.value = str(R.string.plugin_msg_system_install_launch_failed, err.message ?: err.javaClass.simpleName)
            }
        }
    }

    fun onInstallPermissionResult(granted: Boolean) {
        val pending = _pendingSystemInstall.value ?: return
        _pendingSystemInstall.value = null
        if (granted) {
            launchSystemInstallerInternal(pending.apkFile)
        } else {
            _message.value = str(R.string.plugin_msg_install_perm_denied, pending.pluginName)
        }
    }

    fun cancelPendingSystemInstall() {
        _pendingSystemInstall.value = null
    }

    fun inspectLocalApk(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = PluginRepoClient.inspectLocalApk(getApplication(), uri)
            result.onSuccess { preview ->
                _sideloadPreview.value = preview
            }.onFailure { err ->
                _message.value = str(R.string.plugin_msg_invalid_apk, err.message.orEmpty())
            }
        }
    }

    fun confirmSideloadInstall() {
        val preview = _sideloadPreview.value ?: return
        _sideloadPreview.value = null
        if (RecordSettings.rootModeEnabled.value) {
            viewModelScope.launch(Dispatchers.IO) {
                val ok = PluginRepoClient.installSilentlyWithRoot(preview.apkFile)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        _message.value = str(R.string.plugin_msg_root_install_done, preview.manifest.name)
                        refreshInstalled()
                    } else {
                        launchSystemInstallerWithPermissionCheck(preview.manifest.name, preview.apkFile)
                    }
                }
            }
        } else {
            launchSystemInstallerWithPermissionCheck(preview.manifest.name, preview.apkFile)
        }
    }

    fun dismissSideloadPreview() {
        _sideloadPreview.value?.apkFile?.delete()
        _sideloadPreview.value = null
    }

    fun uninstallPlugin(packageName: String) {
        val displayName = installedPlugins.value
            .firstOrNull { it.packageName == packageName }
            ?.manifest?.name
            ?: packageName
        if (RecordSettings.rootModeEnabled.value) {
            viewModelScope.launch(Dispatchers.IO) {
                val ok = PluginRepoClient.uninstallSilentlyWithRoot(packageName)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        _message.value = str(R.string.plugin_msg_root_uninstall_done, displayName)
                        refreshInstalled()
                    } else {
                        PluginRepoClient.launchSystemUninstaller(getApplication(), packageName)
                    }
                }
            }
        } else {
            PluginRepoClient.launchSystemUninstaller(getApplication(), packageName)
        }
    }

    fun openLsposedManager(modulePackageName: String? = null) {
        val app = getApplication<Application>()
        val userId = app.applicationInfo.uid / 100_000
        val validModulePkg = modulePackageName?.takeIf { PACKAGE_NAME_REGEX.matches(it) }
        val moduleUri = validModulePkg?.let { Uri.parse("module://$it:$userId") }
        val candidates = listOf(
            "org.lsposed.manager",
            "io.github.lsposed.manager",
            "org.jingmatrix.lsposed.manager"
        )
        for (pkg in candidates) {
            val launchIntent = app.packageManager.getLaunchIntentForPackage(pkg) ?: continue
            if (moduleUri != null) {
                val targeted = Intent(launchIntent).apply {
                    action = Intent.ACTION_MAIN
                    addCategory(LSPOSED_LAUNCH_CATEGORY)
                    data = moduleUri
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                if (runCatching { app.startActivity(targeted) }.isSuccess) {
                    return
                }
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(launchIntent)
            return
        }
        if (!RecordSettings.rootModeEnabled.value) {
            _message.value = str(R.string.plugin_msg_lsposed_not_found_no_root)
            return
        }
        val fallbackMsg = str(R.string.plugin_msg_lsposed_not_found)
        viewModelScope.launch(Dispatchers.IO) {
            if (moduleUri != null) {
                val moduleOutput = runRootCommand(
                    "[ -d /data/adb/lspd ] && am start -a android.intent.action.MAIN " +
                        "-c $LSPOSED_LAUNCH_CATEGORY -d '$moduleUri' -f 0x10008000 " +
                        "-n com.android.shell/.BugreportWarningActivity"
                )
                val openedModule = moduleOutput != null &&
                    moduleOutput.contains("Starting:") &&
                    !moduleOutput.contains("Error:") &&
                    !moduleOutput.contains("Error type") &&
                    !moduleOutput.contains("Exception")
                if (openedModule) return@launch
            }
            val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "android.telephony.action.SECRET_CODE"
            } else {
                "android.provider.Telephony.SECRET_CODE"
            }
            val openedHome = runRootCommand(
                "[ -d /data/adb/lspd ] && am broadcast -a $action -d android_secret_code://5776733 android"
            )?.contains("Broadcast completed") == true
            if (!openedHome) {
                _message.value = fallbackMsg
            }
        }
    }

    private fun runRootCommand(cmd: String): String? = runCatching {
        val process = ProcessBuilder("su", "-M", "-c", cmd)
            .redirectErrorStream(true)
            .start()
        try {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (finished && process.exitValue() == 0) output else null
        } finally {
            process.destroyForcibly()
        }
    }.getOrNull()

    private companion object {
        const val LSPOSED_LAUNCH_CATEGORY = "org.lsposed.manager.LAUNCH_MANAGER"
        val PACKAGE_NAME_REGEX = Regex("^[A-Za-z0-9_.]+$")
    }

    fun addRepoSource(name: String, url: String) {
        val trimmedUrl = url.trim()
        val allowedHttp = BuildConfig.DEBUG && trimmedUrl.startsWith("http://")
        if (!trimmedUrl.startsWith("https://") && !allowedHttp) {
            _message.value = str(R.string.plugin_msg_repo_https_required)
            return
        }
        val next = _repoSources.value + PluginRepoSource(
            id = "custom_${UUID.randomUUID().toString().take(8)}",
            name = name.trim().ifBlank { trimmedUrl.substringAfter("://").substringBefore('/') },
            url = trimmedUrl,
            official = false,
            enabled = true
        )
        _repoSources.value = next
        PluginPreferencesStore.saveRepoSources(next)
        refreshCatalog()
    }

    fun toggleRepoSource(id: String, enabled: Boolean) {
        val next = _repoSources.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        _repoSources.value = next
        PluginPreferencesStore.saveRepoSources(next)
        refreshCatalog()
    }

    fun removeRepoSource(id: String) {
        val next = _repoSources.value.filterNot { it.id == id && !it.official }
        _repoSources.value = next
        PluginPreferencesStore.saveRepoSources(next)
        refreshCatalog()
    }

    fun clearMessage() {
        _message.value = null
    }
}
