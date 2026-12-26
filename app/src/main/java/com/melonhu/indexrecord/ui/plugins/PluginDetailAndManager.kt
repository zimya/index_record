package com.melonhu.indexrecord.ui.plugins

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Source
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginHealthState
import com.melonhu.indexrecord.plugin.PluginRepoClient
import com.melonhu.indexrecord.plugin.PluginRepoSource
import com.melonhu.indexrecord.plugin.PluginTrustLevel
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.home.HomePullRefreshBar
import com.melonhu.indexrecord.ui.util.rememberAppHapticFeedback
import com.melonhu.indexrecord.viewmodel.BrowseFilter
import com.melonhu.indexrecord.viewmodel.PluginDownloadState
import com.melonhu.indexrecord.viewmodel.PluginInstallPhase
import com.melonhu.indexrecord.viewmodel.PluginManagerViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginManagerScreen(
    onBack: () -> Unit,
    viewModel: PluginManagerViewModel = viewModel()
) {
    val installed by viewModel.installedPlugins.collectAsState()
    val isRefreshingInstalled by viewModel.isRefreshingInstalled.collectAsState()
    val catalog by viewModel.catalogPlugins.collectAsState()
    val isLoadingCatalog by viewModel.isLoadingCatalog.collectAsState()
    val catalogErrors by viewModel.catalogErrors.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val browseFilter by viewModel.browseFilter.collectAsState()
    val downloadState by viewModel.downloadState.collectAsState()
    val sideloadPreview by viewModel.sideloadPreview.collectAsState()
    val pendingSystemInstall by viewModel.pendingSystemInstall.collectAsState()
    val repoSources by viewModel.repoSources.collectAsState()
    val installedTargets by viewModel.installedTargetPackages.collectAsState()
    val message by viewModel.message.collectAsState()

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })
    val coroutineScope = rememberCoroutineScope()
    var lastObservedPage by rememberSaveable { mutableIntStateOf(0) }
    var selectedPluginId by rememberSaveable { mutableStateOf<String?>(null) }
    var lastPlugin by remember { mutableStateOf<InstalledPlugin?>(null) }
    var showRepoDialog by remember { mutableStateOf(false) }
    var trustDialogPlugin by remember { mutableStateOf<InstalledPlugin?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val pullState = rememberPullToRefreshState()
    val appHaptics = rememberAppHapticFeedback()
    val context = LocalContext.current
    val isCurrentPageRefreshing = if (pagerState.currentPage == 0) {
        isRefreshingInstalled
    } else {
        isLoadingCatalog && catalog.isNotEmpty()
    }
    val onCurrentPageRefresh: () -> Unit = {
        if (pagerState.currentPage == 0) {
            viewModel.refreshInstalled()
        } else {
            viewModel.refreshCatalog()
        }
    }

    val apkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.inspectLocalApk(uri)
    }

    val installPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.onInstallPermissionResult(context.packageManager.canRequestPackageInstalls())
    }

    LaunchedEffect(pagerState.currentPage) {
        if (pagerState.currentPage != lastObservedPage) {
            lastObservedPage = pagerState.currentPage
            appHaptics.tabSwitch()
        }
        if (pagerState.currentPage == 1 && catalog.isEmpty() && !isLoadingCatalog) {
            viewModel.refreshCatalog()
        }
    }

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    val selectedPlugin = selectedPluginId?.let { id -> installed.firstOrNull { it.pluginId == id } }
    LaunchedEffect(selectedPlugin) {
        if (selectedPlugin != null) {
            lastPlugin = selectedPlugin
        }
    }

    BackHandler(enabled = selectedPlugin != null) {
        selectedPluginId = null
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                DetailTopAppBar(
                    title = "插件管理",
                    onBack = onBack,
                    actions = {
                        IconButton(onClick = { apkPicker.launch(arrayOf("application/vnd.android.package-archive")) }) {
                            Icon(Icons.Outlined.FileOpen, contentDescription = "导入本地 APK")
                        }
                        IconButton(onClick = { showRepoDialog = true }) {
                            Icon(Icons.Outlined.Source, contentDescription = "仓库源")
                        }
                    }
                )
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .pullToRefresh(
                        isRefreshing = isCurrentPageRefreshing,
                        state = pullState,
                        onRefresh = onCurrentPageRefresh
                    )
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    PrimaryTabRow(
                        selectedTabIndex = pagerState.currentPage,
                        containerColor = Color.Transparent
                    ) {
                        Tab(
                            selected = pagerState.currentPage == 0,
                            onClick = {
                                coroutineScope.launch { pagerState.animateScrollToPage(0) }
                            },
                            text = { Text("已安装 (${installed.size})") }
                        )
                        Tab(
                            selected = pagerState.currentPage == 1,
                            onClick = {
                                coroutineScope.launch { pagerState.animateScrollToPage(1) }
                            },
                            text = { Text("插件市场") }
                        )
                    }

                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) { page ->
                        if (page == 0) {
                            InstalledPluginsTab(
                                plugins = installed,
                                installedTargets = installedTargets,
                                onOpenDetail = { selectedPluginId = it.pluginId },
                                onRequestTrust = { trustDialogPlugin = it },
                                onGoBrowse = {
                                    coroutineScope.launch { pagerState.animateScrollToPage(1) }
                                }
                            )
                        } else {
                            BrowsePluginsTab(
                                catalog = catalog,
                                installed = installed,
                                installedTargets = installedTargets,
                                isLoading = isLoadingCatalog,
                                errors = catalogErrors,
                                searchQuery = searchQuery,
                                filter = browseFilter,
                                downloadState = downloadState,
                                onSearchChange = viewModel::setSearchQuery,
                                onFilterChange = viewModel::setBrowseFilter,
                                onInstall = { item -> viewModel.installRemotePlugin(item) },
                                onRefresh = viewModel::refreshCatalog
                            )
                        }
                    }
                }

                HomePullRefreshBar(
                    state = pullState,
                    isRefreshing = isCurrentPageRefreshing,
                    loading = isCurrentPageRefreshing,
                    syncFraction = null,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }
        }

        // Slide-in Plugin Detail overlay matching SettingsScreen sub-page transitions
        AnimatedVisibility(
            visible = selectedPlugin != null,
            enter = slideInHorizontally(
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                initialOffsetX = { it }
            ) + fadeIn(animationSpec = tween(300)),
            exit = slideOutHorizontally(
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                targetOffsetX = { it }
            ) + fadeOut(animationSpec = tween(300))
        ) {
            val detailPlugin = selectedPlugin ?: lastPlugin
            if (detailPlugin != null) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                    shadowElevation = 8.dp
                ) {
                    PluginDetailScreen(
                        plugin = detailPlugin,
                        installedTargetPackages = installedTargets,
                        isRefreshing = isRefreshingInstalled,
                        onRefresh = viewModel::refreshInstalled,
                        onBack = { selectedPluginId = null },
                        onConfirmTrust = { trustDialogPlugin = detailPlugin },
                        onToggleRootPull = { viewModel.setRootPullAuthorized(detailPlugin.pluginId, it) },
                        onSettingChanged = { key, value -> viewModel.setPluginSetting(detailPlugin.pluginId, key, value) },
                        onResetCircuit = { viewModel.resetCircuitBreaker(detailPlugin.pluginId) },
                        onSyncNow = { viewModel.syncSinglePlugin(detailPlugin) },
                        onOpenLsposed = { viewModel.openLsposedManager() },
                        onUninstall = {
                            viewModel.uninstallPlugin(detailPlugin.packageName)
                            selectedPluginId = null
                        }
                    )
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    trustDialogPlugin?.let { plugin ->
        var allowRoot by remember(plugin.pluginId) { mutableStateOf(RecordSettings.rootModeEnabled.value) }
        AlertDialog(
            onDismissRequest = { trustDialogPlugin = null },
            title = { Text(if (plugin.isNativeHostApp) "启用原生接入应用？" else "启用第三方插件？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (plugin.isNativeHostApp) {
                            "「${plugin.manifest.name}」为非官方签名的原生接入应用，仅可写入其自身包名数据。"
                        } else {
                            "「${plugin.manifest.name}」为非官方签名插件。"
                        }
                    )
                    Text(
                        "目标应用：${plugin.manifest.allTargetPackages().joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "签名：${plugin.signingCertSha256.take(23)}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!plugin.isNativeHostApp && plugin.hasInternetPermission) {
                        Text(
                            "⚠ 声明了联网权限，请确认来源可信。",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (plugin.manifest.capabilities.rootPullSupported) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("允许 Root 直拉", style = MaterialTheme.typography.bodyMedium)
                            Switch(checked = allowRoot, onCheckedChange = { allowRoot = it })
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.confirmPluginTrust(plugin.pluginId, allowRoot)
                    trustDialogPlugin = null
                }) { Text("信任并启用") }
            },
            dismissButton = {
                TextButton(onClick = { trustDialogPlugin = null }) { Text("取消") }
            }
        )
    }

    sideloadPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = viewModel::dismissSideloadPreview,
            title = { Text("安装本地插件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${preview.manifest.name} v${preview.versionName}", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "目标：${preview.manifest.allTargetPackages().joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "签名：${preview.signingCertSha256.take(23)}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (preview.sensitivePermissions.isNotEmpty()) {
                        val labels = preview.sensitivePermissions.joinToString(", ") { it.substringAfterLast('.') }
                        Text(
                            "⚠ 声明了敏感权限（$labels），请确认来源可信。",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else if (preview.declaredPermissions.isNotEmpty()) {
                        Text(
                            "声明权限：${preview.declaredPermissions.joinToString(", ") { it.substringAfterLast('.') }}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text(
                            "✓ 零权限",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = viewModel::confirmSideloadInstall) { Text("安装") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissSideloadPreview) { Text("取消") }
            }
        )
    }

    pendingSystemInstall?.let { pending ->
        AlertDialog(
            onDismissRequest = viewModel::cancelPendingSystemInstall,
            title = { Text("需要安装权限") },
            text = {
                Text("当前未开启 Root 静默安装，需要授予「安装未知应用」权限以拉起系统自带包管理器安装「${pending.pluginName}」。")
            },
            confirmButton = {
                Button(onClick = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    )
                    runCatching {
                        installPermissionLauncher.launch(intent)
                    }.onFailure {
                        val fallback = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        )
                        runCatching { installPermissionLauncher.launch(fallback) }
                            .onFailure { viewModel.onInstallPermissionResult(false) }
                    }
                }) { Text("去开启") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelPendingSystemInstall) { Text("取消") }
            }
        )
    }

    if (showRepoDialog) {
        RepoSourcesDialog(
            sources = repoSources,
            onDismiss = { showRepoDialog = false },
            onAdd = viewModel::addRepoSource,
            onToggle = viewModel::toggleRepoSource,
            onRemove = viewModel::removeRepoSource
        )
    }
}

@Composable
private fun InstalledPluginsTab(
    plugins: List<InstalledPlugin>,
    installedTargets: Set<String>,
    onOpenDetail: (InstalledPlugin) -> Unit,
    onRequestTrust: (InstalledPlugin) -> Unit,
    onGoBrowse: () -> Unit
) {
    if (plugins.isEmpty()) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = maxHeight + 1.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Outlined.Extension,
                                contentDescription = null,
                                modifier = Modifier.size(32.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text("尚未安装插件", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "可从插件市场下载，或点击右上角导入本地 APK。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    FilledTonalButton(
                        onClick = onGoBrowse,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text("前往插件市场")
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        items(plugins, key = { it.pluginId }) { plugin ->
            InstalledPluginCard(
                plugin = plugin,
                installedTargets = installedTargets,
                onClick = { onOpenDetail(plugin) },
                onRequestTrust = { onRequestTrust(plugin) }
            )
        }
    }
}

@Composable
private fun InstalledPluginCard(
    plugin: InstalledPlugin,
    installedTargets: Set<String>,
    onClick: () -> Unit,
    onRequestTrust: () -> Unit
) {
    val cardColor = MaterialTheme.colorScheme.surfaceContainerLow
    val dotColor = when (plugin.healthState) {
        PluginHealthState.ACTIVE -> Color(0xFF2E963D)
        PluginHealthState.UNKNOWN_UNREACHABLE -> MaterialTheme.colorScheme.outlineVariant
        PluginHealthState.INACTIVE_LSPOSED,
        PluginHealthState.INACTIVE_NATIVE,
        PluginHealthState.PENDING_TRUST -> Color(0xFFE68A00)
        PluginHealthState.CIRCUIT_OPEN, PluginHealthState.INCOMPATIBLE -> MaterialTheme.colorScheme.error
    }
    val trustText = when (plugin.trustLevel) {
        PluginTrustLevel.OFFICIAL -> "官方"
        PluginTrustLevel.VERIFIED -> "认证"
        PluginTrustLevel.LOCAL -> "本地"
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = cardColor,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp)
        ) {
            Box(modifier = Modifier.size(50.dp), contentAlignment = Alignment.Center) {
                InstalledPluginIcon(
                    packageName = plugin.packageName,
                    versionCode = plugin.versionCode,
                    size = 46.dp,
                    cornerRadius = 13.dp
                )
                Box(
                    modifier = Modifier
                        .size(13.dp)
                        .align(Alignment.BottomEnd)
                        .clip(CircleShape)
                        .background(dotColor)
                        .border(2.dp, cardColor, CircleShape)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = plugin.manifest.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    ExpressivePill(
                        text = trustText,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    if (plugin.isNativeHostApp) {
                        ExpressivePill(
                            text = "原生",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    Text(
                        text = "v${plugin.versionName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val targetsDesc = plugin.manifest.platforms.flatMap { it.targetPackages }.joinToString(" · ") { t ->
                    val label = t.label.ifBlank { t.packageName }
                    if (t.packageName in installedTargets) label else "$label(未装)"
                }
                Text(
                    text = targetsDesc.ifBlank { plugin.pluginId },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val showInternetWarning = !plugin.isNativeHostApp && plugin.hasInternetPermission
                val nonInternetSensitive = if (plugin.isNativeHostApp) {
                    plugin.sensitivePermissions.filterNot { it == android.Manifest.permission.INTERNET }
                } else {
                    plugin.sensitivePermissions
                }
                if (nonInternetSensitive.isNotEmpty() || showInternetWarning || plugin.circuitOpen ||
                    plugin.healthState == PluginHealthState.INACTIVE_LSPOSED ||
                    plugin.healthState == PluginHealthState.INACTIVE_NATIVE
                ) {
                    Spacer(Modifier.height(3.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (showInternetWarning) {
                            ExpressivePill("联网权限", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                        } else if (nonInternetSensitive.isNotEmpty()) {
                            ExpressivePill("${nonInternetSensitive.size} 项敏感权限", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                        }
                        if (plugin.circuitOpen) {
                            ExpressivePill("已熔断", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                        }
                        if (plugin.healthState == PluginHealthState.INACTIVE_LSPOSED) {
                            ExpressivePill("未激活", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                        } else if (plugin.healthState == PluginHealthState.INACTIVE_NATIVE) {
                            ExpressivePill("未开启", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                        }
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            if (!plugin.trustConfirmed && plugin.protocolCompatible) {
                FilledTonalButton(
                    onClick = onRequestTrust,
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text("信任")
                }
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BrowsePluginsTab(
    catalog: List<PluginRepoClient.CatalogPlugin>,
    installed: List<InstalledPlugin>,
    installedTargets: Set<String>,
    isLoading: Boolean,
    errors: List<String>,
    searchQuery: String,
    filter: BrowseFilter,
    downloadState: PluginDownloadState?,
    onSearchChange: (String) -> Unit,
    onFilterChange: (BrowseFilter) -> Unit,
    onInstall: (PluginRepoClient.CatalogPlugin) -> Unit,
    onRefresh: () -> Unit
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val installedById = remember(installed) { installed.associateBy { it.pluginId } }
    val isAnyDownloading = downloadState != null

    val filtered = remember(catalog, searchQuery, filter, installedTargets) {
        val q = searchQuery.trim().lowercase()
        catalog.filter { item ->
            val e = item.entry
            val matchesQuery = q.isEmpty() ||
                e.name.lowercase().contains(q) ||
                e.summary.lowercase().contains(q) ||
                e.pluginId.lowercase().contains(q) ||
                e.targetPackages.any { it.lowercase().contains(q) }
            val matchesFilter = when (filter) {
                BrowseFilter.ALL -> true
                BrowseFilter.RECOMMENDED -> e.targetPackages.any { it in installedTargets }
                BrowseFilter.OFFICIAL -> e.trustLevel.equals("OFFICIAL", ignoreCase = true)
                BrowseFilter.COMMUNITY -> !e.trustLevel.equals("OFFICIAL", ignoreCase = true)
            }
            matchesQuery && matchesFilter
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Search box matching SearchScreen.kt's exact UI
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = {
                Text(
                    text = "搜索插件、平台或包名",
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    tint = if (searchQuery.isNotEmpty()) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchChange("") }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.common_clear)
                        )
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                unfocusedBorderColor = Color.Transparent,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = { keyboardController?.hide() }
            )
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                FilterChip(
                    selected = filter == BrowseFilter.ALL,
                    onClick = { onFilterChange(BrowseFilter.ALL) },
                    label = { Text("全部") },
                    shape = RoundedCornerShape(20.dp)
                )
            }
            item {
                FilterChip(
                    selected = filter == BrowseFilter.RECOMMENDED,
                    onClick = { onFilterChange(BrowseFilter.RECOMMENDED) },
                    label = { Text("已装应用推荐") },
                    shape = RoundedCornerShape(20.dp)
                )
            }
            item {
                FilterChip(
                    selected = filter == BrowseFilter.OFFICIAL,
                    onClick = { onFilterChange(BrowseFilter.OFFICIAL) },
                    label = { Text("官方") },
                    shape = RoundedCornerShape(20.dp)
                )
            }
            item {
                FilterChip(
                    selected = filter == BrowseFilter.COMMUNITY,
                    onClick = { onFilterChange(BrowseFilter.COMMUNITY) },
                    label = { Text("社区") },
                    shape = RoundedCornerShape(20.dp)
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (isLoading && catalog.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    LoadingIndicator()
                }
            } else if (filtered.isEmpty()) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val minBodyHeight = if (errors.isEmpty()) {
                        maxHeight + 1.dp
                    } else {
                        (maxHeight - 80.dp).coerceAtLeast(240.dp)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                    ) {
                        if (errors.isNotEmpty()) {
                            CatalogErrorBanner(errors = errors, onRefresh = onRefresh)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = minBodyHeight)
                                .padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "暂无匹配插件",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                val deduplicated = remember(filtered) {
                    filtered.distinctBy { "${it.source.id}:${it.entry.pluginId}" }
                }
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (errors.isNotEmpty()) {
                        item(key = "catalog_errors") {
                            CatalogErrorBanner(
                                errors = errors,
                                onRefresh = onRefresh,
                                horizontalPadding = 0.dp
                            )
                        }
                    }
                    items(deduplicated, key = { "${it.source.id}:${it.entry.pluginId}" }) { item ->
                        val entry = item.entry
                        val local = installedById[entry.pluginId]
                        val hasUpdate = local != null && entry.latestVersion.versionCode > local.versionCode
                        val isThisPluginBusy = downloadState?.let {
                            it.pluginId == entry.pluginId &&
                                (it.sourceId.isEmpty() || it.sourceId == item.source.id)
                        } == true
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 14.dp)
                            ) {
                                if (local != null) {
                                    InstalledPluginIcon(
                                        packageName = local.packageName,
                                        versionCode = local.versionCode,
                                        size = 46.dp,
                                        cornerRadius = 13.dp
                                    )
                                } else {
                                    RemotePluginIcon(
                                        iconUrl = entry.iconUrl,
                                        size = 46.dp,
                                        cornerRadius = 13.dp
                                    )
                                }
                                Spacer(Modifier.width(14.dp))
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = entry.name,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        Text(
                                            text = "v${entry.latestVersion.versionName}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (entry.summary.isNotBlank()) {
                                        Text(
                                            text = entry.summary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Text(
                                        text = "${item.source.name} · ${entry.author}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.outline,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                when {
                                    isThisPluginBusy -> {
                                        val dl = downloadState!!
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.size(width = 72.dp, height = 40.dp)
                                        ) {
                                            val pct = dl.progress
                                            if (dl.phase == PluginInstallPhase.DOWNLOADING && pct != null && pct > 0) {
                                                val animatedProgress by animateFloatAsState(
                                                    targetValue = (pct / 100f).coerceIn(0f, 1f),
                                                    label = "pluginDownloadProgress"
                                                )
                                                CircularProgressIndicator(
                                                    progress = { animatedProgress },
                                                    modifier = Modifier.size(34.dp),
                                                    strokeWidth = 3.dp,
                                                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                                                )
                                                Text(
                                                    text = "$pct%",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            } else {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(32.dp),
                                                    strokeWidth = 3.dp,
                                                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                                                )
                                            }
                                        }
                                    }
                                    local == null -> FilledTonalButton(
                                        enabled = !isAnyDownloading,
                                        onClick = { onInstall(item) },
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                    ) {
                                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("安装")
                                    }
                                    hasUpdate -> Button(
                                        enabled = !isAnyDownloading,
                                        onClick = { onInstall(item) },
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                    ) { Text("更新") }
                                    else -> OutlinedButton(
                                        enabled = false,
                                        onClick = {},
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                    ) { Text("已安装") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogErrorBanner(
    errors: List<String>,
    onRefresh: () -> Unit,
    horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Icon(
                Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = errors.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            TextButton(onClick = onRefresh) { Text("重试") }
        }
    }
}

@Composable
private fun RepoSourcesDialog(
    sources: List<PluginRepoSource>,
    onDismiss: () -> Unit,
    onAdd: (String, String) -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onRemove: (String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("插件仓库源") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                sources.forEach { source ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(source.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                source.url,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Switch(checked = source.enabled, onCheckedChange = { onToggle(source.id, it) })
                        if (!source.official) {
                            IconButton(onClick = { onRemove(source.id) }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "删除")
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称（可选）") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("index.json 地址") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                FilledTonalButton(
                    onClick = {
                        if (url.isNotBlank()) {
                            onAdd(name, url)
                            name = ""
                            url = ""
                        }
                    },
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("添加源")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        }
    )
}
