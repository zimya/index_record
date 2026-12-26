package com.melonhu.indexrecord.viewmodel

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.melonhu.indexrecord.BuildConfig
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import com.melonhu.indexrecord.plugin.PluginPreferencesStore
import com.melonhu.indexrecord.plugin.PluginProtocol
import com.melonhu.indexrecord.plugin.PluginRepoClient
import com.melonhu.indexrecord.plugin.PluginRepoSource
import com.melonhu.indexrecord.plugin.RemotePluginEntry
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

    fun syncSinglePlugin(plugin: InstalledPlugin) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val targets = plugin.manifest.allTargetPackages()
            if (RecordSettings.rootModeEnabled.value && plugin.rootPullAuthorized && plugin.manifest.capabilities.rootPullSupported) {
                val rootResult = RootQueueSyncer.syncAll(app, ObjectBox.store)
                DataProcessor.requestProcessing(retryRetained = true)
                _message.value = when (rootResult) {
                    is RootQueueSyncer.SyncResult.Success ->
                        "已完成「${plugin.manifest.name}」Root 同步（拉取 ${rootResult.pulled} 条）"
                    is RootQueueSyncer.SyncResult.RootUnavailable -> {
                        if (targets.isNotEmpty()) HomeSyncCoordinator(app, viewModelScope).sendSyncBroadcast(targets)
                        "Root 不可用，已回退广播同步「${plugin.manifest.name}」"
                    }
                }
            } else {
                if (targets.isNotEmpty()) {
                    HomeSyncCoordinator(app, viewModelScope).sendSyncBroadcast(targets)
                }
                DataProcessor.requestProcessing(retryRetained = true)
                _message.value = "已向 ${plugin.manifest.name} 目标应用发送同步请求"
            }
        }
    }

    fun installRemotePlugin(item: PluginRepoClient.CatalogPlugin, useProxy: Boolean = false) {
        val entry = item.entry
        if (_downloadState.value != null) return
        if (entry.minHostVersionCode > BuildConfig.VERSION_CODE) {
            _message.value = "「${entry.name}」需要更新主应用版本后才能安装"
            return
        }
        val apk = PluginRepoClient.selectBestApk(entry.latestVersion.apks)
        if (apk == null || apk.downloadUrl.isBlank()) {
            _message.value = "未找到适用于当前设备架构的插件包"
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
                            _message.value = "${entry.name} 已通过 Root 静默安装"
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
                _message.value = "下载或校验失败: ${e.message ?: e.javaClass.simpleName}"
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
                    _message.value = "系统安装器安装失败: $errMsg"
                }
            ).onFailure { err ->
                _message.value = "无法拉起系统安装器: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    fun onInstallPermissionResult(granted: Boolean) {
        val pending = _pendingSystemInstall.value ?: return
        _pendingSystemInstall.value = null
        if (granted) {
            launchSystemInstallerInternal(pending.apkFile)
        } else {
            _message.value = "需要开启「安装未知应用」权限才能安装「${pending.pluginName}」"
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
                _message.value = "无效的插件安装包: ${err.message}"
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
                        _message.value = "${preview.manifest.name} 已通过 Root 静默安装"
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
                        _message.value = "$displayName 已通过 Root 静默卸载"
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

    fun openLsposedManager() {
        val app = getApplication<Application>()
        val candidates = listOf(
            "org.lsposed.manager",
            "io.github.lsposed.manager",
            "org.jingmatrix.lsposed.manager"
        )
        for (pkg in candidates) {
            val intent = app.packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(intent)
                return
            }
        }
        val fallbackMsg = "未找到 LSPosed 管理器桌面入口，请通过系统通知或拨号盘 *#*#5776733#*#* 打开"
        if (!RecordSettings.rootModeEnabled.value) {
            _message.value = fallbackMsg
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val opened = runCatching {
                val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    "android.telephony.action.SECRET_CODE"
                } else {
                    "android.provider.Telephony.SECRET_CODE"
                }
                val cmd = "[ -d /data/adb/lspd ] && am broadcast -a $action -d android_secret_code://5776733 android"
                val process = ProcessBuilder("su", "-M", "-c", cmd)
                    .redirectErrorStream(true)
                    .start()
                try {
                    val output = process.inputStream.bufferedReader().use { it.readText() }
                    val finished = process.waitFor(5, TimeUnit.SECONDS)
                    finished && process.exitValue() == 0 && output.contains("Broadcast completed")
                } finally {
                    process.destroyForcibly()
                }
            }.getOrDefault(false)
            if (!opened) {
                _message.value = fallbackMsg
            }
        }
    }

    fun addRepoSource(name: String, url: String) {
        val trimmedUrl = url.trim()
        val allowedHttp = BuildConfig.DEBUG && trimmedUrl.startsWith("http://")
        if (!trimmedUrl.startsWith("https://") && !allowedHttp) {
            _message.value = "仓库地址必须以 https:// 开头"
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
