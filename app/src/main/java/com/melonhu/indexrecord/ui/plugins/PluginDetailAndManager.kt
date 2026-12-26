package com.melonhu.indexrecord.ui.plugins

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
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
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginHealthState
import com.melonhu.indexrecord.plugin.PluginRepoClient
import com.melonhu.indexrecord.plugin.PluginRepoSource
import com.melonhu.indexrecord.plugin.PluginTrustLevel
import com.melonhu.indexrecord.plugin.RuntimeStatusSource
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.home.HomePullRefreshBar
import com.melonhu.indexrecord.ui.util.rememberAppHapticFeedback
import com.melonhu.indexrecord.viewmodel.BrowseFilter
import com.melonhu.indexrecord.viewmodel.PluginDownloadState
import com.melonhu.indexrecord.viewmodel.PluginInstallPhase
import com.melonhu.indexrecord.viewmodel.PluginManagerViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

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
                    title = stringResource(R.string.settings_section_plugins),
                    onBack = onBack,
                    actions = {
                        IconButton(onClick = { apkPicker.launch(arrayOf("application/vnd.android.package-archive")) }) {
                            Icon(Icons.Outlined.FileOpen, contentDescription = stringResource(R.string.plugin_action_import_apk))
                        }
                        IconButton(onClick = { showRepoDialog = true }) {
                            Icon(Icons.Outlined.Source, contentDescription = stringResource(R.string.plugin_action_repo_sources))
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
                        containerColor = Color.Transparent,
                        divider = {}
                    ) {
                        Tab(
                            selected = pagerState.currentPage == 0,
                            onClick = {
                                coroutineScope.launch { pagerState.animateScrollToPage(0) }
                            },
                            text = { Text(stringResource(R.string.plugin_tab_installed, installed.size)) }
                        )
                        Tab(
                            selected = pagerState.currentPage == 1,
                            onClick = {
                                coroutineScope.launch { pagerState.animateScrollToPage(1) }
                            },
                            text = { Text(stringResource(R.string.plugin_tab_market)) }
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
                                onRefresh = viewModel::refreshCatalog,
                                pullState = pullState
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
                        onOpenLsposed = { viewModel.openLsposedManager(detailPlugin.packageName) },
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
            title = {
                Text(
                    stringResource(
                        if (plugin.isNativeHostApp) {
                            R.string.plugin_trust_dialog_title_native
                        } else {
                            R.string.plugin_trust_dialog_title_third_party
                        }
                    )
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            if (plugin.isNativeHostApp) {
                                R.string.plugin_trust_dialog_body_native
                            } else {
                                R.string.plugin_trust_dialog_body_third_party
                            },
                            plugin.manifest.name
                        )
                    )
                    Text(
                        stringResource(R.string.plugin_label_target_apps, plugin.manifest.allTargetPackages().joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.plugin_label_signature, plugin.signingCertSha256.take(23)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!plugin.isNativeHostApp && plugin.hasInternetPermission) {
                        Text(
                            stringResource(R.string.plugin_warning_internet_untrusted),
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
                            Text(stringResource(R.string.plugin_allow_root_pull), style = MaterialTheme.typography.bodyMedium)
                            Switch(checked = allowRoot, onCheckedChange = { allowRoot = it })
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.confirmPluginTrust(plugin.pluginId, allowRoot)
                    trustDialogPlugin = null
                }) { Text(stringResource(R.string.plugin_action_trust_and_enable)) }
            },
            dismissButton = {
                TextButton(onClick = { trustDialogPlugin = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    sideloadPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = viewModel::dismissSideloadPreview,
            title = { Text(stringResource(R.string.plugin_sideload_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${preview.manifest.name} v${preview.versionName}", style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.plugin_label_target_short, preview.manifest.allTargetPackages().joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.plugin_label_signature, preview.signingCertSha256.take(23)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (preview.sensitivePermissions.isNotEmpty()) {
                        val labels = preview.sensitivePermissions.joinToString(", ") { it.substringAfterLast('.') }
                        Text(
                            stringResource(R.string.plugin_warning_sensitive_permissions, labels),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else if (preview.declaredPermissions.isNotEmpty()) {
                        Text(
                            stringResource(
                                R.string.plugin_label_declared_permissions,
                                preview.declaredPermissions.joinToString(", ") { it.substringAfterLast('.') }
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text(
                            stringResource(R.string.plugin_label_zero_permissions_checked),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = viewModel::confirmSideloadInstall) { Text(stringResource(R.string.plugin_action_install)) }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissSideloadPreview) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingSystemInstall?.let { pending ->
        AlertDialog(
            onDismissRequest = viewModel::cancelPendingSystemInstall,
            title = { Text(stringResource(R.string.plugin_install_perm_title)) },
            text = {
                Text(stringResource(R.string.plugin_install_perm_message, pending.pluginName))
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
                }) { Text(stringResource(R.string.plugin_action_go_enable)) }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelPendingSystemInstall) { Text(stringResource(R.string.common_cancel)) }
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
                    Text(
                        stringResource(R.string.plugin_empty_installed_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        stringResource(R.string.plugin_empty_installed_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    FilledTonalButton(
                        onClick = onGoBrowse,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text(stringResource(R.string.plugin_action_go_market))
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
        PluginTrustLevel.OFFICIAL -> stringResource(R.string.plugin_trust_official)
        PluginTrustLevel.VERIFIED -> stringResource(R.string.plugin_trust_verified)
        PluginTrustLevel.LOCAL -> stringResource(R.string.plugin_trust_local)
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
                            text = stringResource(R.string.plugin_badge_native),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    val statusSource = plugin.runtimeStatus.statusSource
                    val (statusLabel, statusTint) = when {
                        plugin.isNativeHostApp && plugin.runtimeStatus.nativeIntegrated ->
                            stringResource(R.string.plugin_status_active) to MaterialTheme.colorScheme.primary
                        plugin.isNativeHostApp ->
                            stringResource(R.string.plugin_status_disabled) to MaterialTheme.colorScheme.error
                        statusSource == RuntimeStatusSource.ROOT_LSPOSED_DB && plugin.runtimeStatus.lsposedActive ->
                            stringResource(R.string.plugin_status_active) to MaterialTheme.colorScheme.primary
                        statusSource == RuntimeStatusSource.ROOT_LSPOSED_DB ->
                            stringResource(R.string.plugin_status_inactive) to MaterialTheme.colorScheme.error
                        else ->
                            stringResource(R.string.plugin_status_unknown) to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    ExpressivePill(
                        text = statusLabel,
                        containerColor = statusTint.copy(alpha = 0.12f),
                        contentColor = statusTint
                    )
                }
                val context = LocalContext.current
                val targetsDesc = plugin.manifest.platforms.flatMap { it.targetPackages }.joinToString(" · ") { t ->
                    val label = t.label.ifBlank { t.packageName }
                    if (t.packageName in installedTargets) {
                        label
                    } else {
                        context.getString(R.string.plugin_target_not_installed_suffix, label)
                    }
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
                if (nonInternetSensitive.isNotEmpty() || showInternetWarning || plugin.circuitOpen) {
                    Spacer(Modifier.height(3.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (showInternetWarning) {
                            ExpressivePill(stringResource(R.string.plugin_perm_internet), MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                        } else if (nonInternetSensitive.isNotEmpty()) {
                            ExpressivePill(stringResource(R.string.plugin_perm_sensitive_count, nonInternetSensitive.size), MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                        }
                        if (plugin.circuitOpen) {
                            ExpressivePill(stringResource(R.string.plugin_status_circuit_open), MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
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
                    Text(stringResource(R.string.plugin_action_trust))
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
    onRefresh: () -> Unit,
    pullState: PullToRefreshState
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val coroutineScope = rememberCoroutineScope()
    val installedById = remember(installed) { installed.associateBy { it.pluginId } }
    val isAnyDownloading = downloadState != null

    // Pull-to-reveal search state: starts collapsed, expands 1:1 with pull distance,
    // and only allows outer pullToRefresh on a subsequent drag after full expansion.
    var maxSearchHeightPx by remember { mutableFloatStateOf(0f) }
    var revealPx by remember { mutableFloatStateOf(0f) }
    var isSearchFocused by remember { mutableStateOf(false) }
    var expandedInGesture by remember { mutableStateOf(false) }
    var snapJob by remember { mutableStateOf<Job?>(null) }

    val isSearchPinned = searchQuery.isNotEmpty() || isSearchFocused
    val currentPinned by rememberUpdatedState(isSearchPinned)

    LaunchedEffect(isSearchPinned, maxSearchHeightPx) {
        if (isSearchPinned && maxSearchHeightPx > 0f) {
            snapJob?.cancel()
            revealPx = maxSearchHeightPx
        }
    }

    val revealConnection = remember(pullState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y >= 0f || source != NestedScrollSource.UserInput || maxSearchHeightPx <= 0f) {
                    return Offset.Zero
                }
                if (pullState.distanceFraction > 0f || currentPinned || revealPx <= 0f) {
                    return Offset.Zero
                }
                val next = (revealPx + available.y).coerceIn(0f, maxSearchHeightPx)
                val delta = next - revealPx
                if (delta == 0f) return Offset.Zero
                snapJob?.cancel()
                revealPx = next
                return Offset(0f, delta)
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (available.y <= 0f || source != NestedScrollSource.UserInput || maxSearchHeightPx <= 0f) {
                    return Offset.Zero
                }
                if (revealPx < maxSearchHeightPx) {
                    expandedInGesture = true
                    snapJob?.cancel()
                    revealPx = (revealPx + available.y).coerceIn(0f, maxSearchHeightPx)
                    return Offset(0f, available.y)
                }
                if (expandedInGesture) {
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val shouldConsume = expandedInGesture && available.y > 0f
                expandedInGesture = false
                if (maxSearchHeightPx > 0f &&
                    pullState.distanceFraction == 0f &&
                    revealPx > 0f && revealPx < maxSearchHeightPx
                ) {
                    val target = if (revealPx >= maxSearchHeightPx * 0.5f || currentPinned) {
                        maxSearchHeightPx
                    } else {
                        0f
                    }
                    snapJob?.cancel()
                    snapJob = coroutineScope.launch {
                        animate(initialValue = revealPx, targetValue = target) { value, _ ->
                            revealPx = value
                        }
                    }
                }
                return if (shouldConsume) Velocity(0f, available.y) else Velocity.Zero
            }
        }
    }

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(revealConnection)
    ) {
        // Collapsible search box matching SearchScreen.kt's exact UI
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clipToBounds()
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    val measuredHeight = placeable.height.toFloat()
                    if (maxSearchHeightPx != measuredHeight) {
                        maxSearchHeightPx = measuredHeight
                    }
                    val height = if (isSearchPinned) {
                        placeable.height
                    } else {
                        revealPx.roundToInt().coerceIn(0, placeable.height)
                    }
                    layout(placeable.width, height) {
                        if (height > 0) {
                            placeable.placeRelative(0, height - placeable.height)
                        }
                    }
                }
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .onFocusChanged { isSearchFocused = it.isFocused },
                placeholder = {
                    Text(
                        text = stringResource(R.string.plugin_search_placeholder),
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
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                FilterChip(
                    selected = filter == BrowseFilter.ALL,
                    onClick = { onFilterChange(BrowseFilter.ALL) },
                    label = { Text(stringResource(R.string.plugin_filter_all)) }
                )
            }
            item {
                FilterChip(
                    selected = filter == BrowseFilter.RECOMMENDED,
                    onClick = { onFilterChange(BrowseFilter.RECOMMENDED) },
                    label = { Text(stringResource(R.string.plugin_filter_recommended)) }
                )
            }
            item {
                FilterChip(
                    selected = filter == BrowseFilter.OFFICIAL,
                    onClick = { onFilterChange(BrowseFilter.OFFICIAL) },
                    label = { Text(stringResource(R.string.plugin_trust_official)) }
                )
            }
            item {
                FilterChip(
                    selected = filter == BrowseFilter.COMMUNITY,
                    onClick = { onFilterChange(BrowseFilter.COMMUNITY) },
                    label = { Text(stringResource(R.string.plugin_filter_community)) }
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
                    val minBodyHeight = maxHeight + 1.dp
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
                                text = stringResource(R.string.plugin_empty_market),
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
                                    val sourceName = if (item.source.official) {
                                        stringResource(R.string.plugin_official_repo_name)
                                    } else {
                                        item.source.name
                                    }
                                    Text(
                                        text = "$sourceName · ${entry.author}",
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
                                        Text(stringResource(R.string.plugin_action_install))
                                    }
                                    hasUpdate -> Button(
                                        enabled = !isAnyDownloading,
                                        onClick = { onInstall(item) },
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                    ) { Text(stringResource(R.string.plugin_action_update)) }
                                    else -> OutlinedButton(
                                        enabled = false,
                                        onClick = {},
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                    ) { Text(stringResource(R.string.plugin_action_installed)) }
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
            TextButton(onClick = onRefresh) { Text(stringResource(R.string.common_retry)) }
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
        title = { Text(stringResource(R.string.plugin_repo_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                sources.forEach { source ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = if (source.official) stringResource(R.string.plugin_official_repo_name) else source.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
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
                                Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.plugin_action_delete))
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.plugin_repo_name_label)) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.plugin_repo_url_label)) },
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
                    Text(stringResource(R.string.plugin_action_add_source))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.plugin_action_done)) }
        }
    )
}
