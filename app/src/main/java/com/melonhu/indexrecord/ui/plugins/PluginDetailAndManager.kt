package com.melonhu.indexrecord.ui.plugins

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Source
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginHealthState
import com.melonhu.indexrecord.plugin.PluginRepoClient
import com.melonhu.indexrecord.plugin.PluginRepoSource
import com.melonhu.indexrecord.plugin.PluginTrustLevel
import com.melonhu.indexrecord.viewmodel.BrowseFilter
import com.melonhu.indexrecord.viewmodel.PluginManagerViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginManagerScreen(
    onBack: () -> Unit,
    viewModel: PluginManagerViewModel = viewModel()
) {
    val installed by viewModel.installedPlugins.collectAsState()
    val catalog by viewModel.catalogPlugins.collectAsState()
    val isLoadingCatalog by viewModel.isLoadingCatalog.collectAsState()
    val catalogErrors by viewModel.catalogErrors.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val browseFilter by viewModel.browseFilter.collectAsState()
    val downloadState by viewModel.downloadState.collectAsState()
    val sideloadPreview by viewModel.sideloadPreview.collectAsState()
    val repoSources by viewModel.repoSources.collectAsState()
    val installedTargets by viewModel.installedTargetPackages.collectAsState()
    val message by viewModel.message.collectAsState()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var selectedPluginId by rememberSaveable { mutableStateOf<String?>(null) }
    var showRepoDialog by remember { mutableStateOf(false) }
    var trustDialogPlugin by remember { mutableStateOf<InstalledPlugin?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    val apkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.inspectLocalApk(uri)
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab == 1 && catalog.isEmpty() && !isLoadingCatalog) {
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
    if (selectedPlugin != null) {
        BackHandler { selectedPluginId = null }
        PluginDetailScreen(
            plugin = selectedPlugin,
            installedTargetPackages = installedTargets,
            onBack = { selectedPluginId = null },
            onToggleEnabled = { enabled ->
                if (enabled && !selectedPlugin.trustConfirmed) {
                    trustDialogPlugin = selectedPlugin
                } else {
                    viewModel.setPluginEnabled(selectedPlugin.pluginId, enabled)
                }
            },
            onToggleRootPull = { viewModel.setRootPullAuthorized(selectedPlugin.pluginId, it) },
            onSettingChanged = { key, value -> viewModel.setPluginSetting(selectedPlugin.pluginId, key, value) },
            onResetCircuit = { viewModel.resetCircuitBreaker(selectedPlugin.pluginId) },
            onSyncNow = { viewModel.syncSinglePlugin(selectedPlugin) },
            onOpenLsposed = { viewModel.openLsposedManager() },
            onUninstall = {
                viewModel.uninstallPlugin(selectedPlugin.packageName)
                selectedPluginId = null
            }
        )
    } else {
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = { Text("插件管理") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    },
                    actions = {
                        IconButton(onClick = { apkPicker.launch(arrayOf("application/vnd.android.package-archive")) }) {
                            Icon(Icons.Outlined.FileOpen, contentDescription = "从本地 APK 安装")
                        }
                        IconButton(onClick = { showRepoDialog = true }) {
                            Icon(Icons.Outlined.Source, contentDescription = "仓库源管理")
                        }
                        IconButton(onClick = {
                            viewModel.refreshInstalled()
                            if (selectedTab == 1) viewModel.refreshCatalog()
                        }) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "刷新")
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("已安装 (${installed.size})") }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("插件市场") }
                    )
                }

                downloadState?.let { dl ->
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text("正在下载 ${dl.pluginId} (${dl.progress}%)", style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { dl.progress / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                if (selectedTab == 0) {
                    InstalledPluginsTab(
                        plugins = installed,
                        installedTargets = installedTargets,
                        onOpenDetail = { selectedPluginId = it.pluginId },
                        onToggleEnabled = { plugin, enabled ->
                            if (enabled && !plugin.trustConfirmed) {
                                trustDialogPlugin = plugin
                            } else {
                                viewModel.setPluginEnabled(plugin.pluginId, enabled)
                            }
                        },
                        onGoBrowse = { selectedTab = 1 }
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
                        isDownloading = downloadState != null,
                        onSearchChange = viewModel::setSearchQuery,
                        onFilterChange = viewModel::setBrowseFilter,
                        onInstall = { entry -> viewModel.installRemotePlugin(entry) },
                        onRefresh = viewModel::refreshCatalog
                    )
                }
            }
        }
    }

    trustDialogPlugin?.let { plugin ->
        var allowRoot by remember(plugin.pluginId) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { trustDialogPlugin = null },
            title = { Text("信任并启用第三方插件？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("插件「${plugin.manifest.name}」并非官方签名，启用前请核对以下信息：")
                    Text("目标应用：${plugin.manifest.allTargetPackages().joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    Text("签名 SHA-256：${plugin.signingCertSha256.take(29)}...", style = MaterialTheme.typography.bodySmall)
                    if (plugin.hasInternetPermission) {
                        Text(
                            "⚠ 警告：该插件声明了 INTERNET 联网权限，存在数据外传风险！",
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
                            Text("允许 Root 模式直拉队列", style = MaterialTheme.typography.bodyMedium)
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
                    Text("${preview.manifest.name} (${preview.versionName})", style = MaterialTheme.typography.titleSmall)
                    Text("插件 ID：${preview.manifest.pluginId}", style = MaterialTheme.typography.bodySmall)
                    Text("目标应用：${preview.manifest.allTargetPackages().joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    Text("签名指纹：${preview.signingCertSha256.take(29)}...", style = MaterialTheme.typography.bodySmall)
                    if (preview.hasInternetPermission) {
                        Text(
                            "⚠ 该安装包声明了 INTERNET 联网权限，请确认来源可信。",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text("✓ 无联网或高危权限", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = viewModel::confirmSideloadInstall) { Text("继续安装") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissSideloadPreview) { Text("取消") }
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
    onToggleEnabled: (InstalledPlugin, Boolean) -> Unit,
    onGoBrowse: () -> Unit
) {
    if (plugins.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(
                    Icons.Outlined.Extension,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.outline
                )
                Text("尚未安装采集插件", style = MaterialTheme.typography.titleMedium)
                Text(
                    "小茵记录现在通过独立 LSPosed 插件进行数据采集。你可以从插件市场下载，或点击右上角导入本地 APK。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = onGoBrowse) { Text("浏览插件市场") }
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
                onToggle = { onToggleEnabled(plugin, it) }
            )
        }
    }
}

@Composable
private fun InstalledPluginCard(
    plugin: InstalledPlugin,
    installedTargets: Set<String>,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    val dotColor = when (plugin.healthState) {
        PluginHealthState.ACTIVE -> Color(0xFF2E963D)
        PluginHealthState.INACTIVE_LSPOSED, PluginHealthState.PENDING_TRUST -> Color(0xFFE68A00)
        PluginHealthState.CIRCUIT_OPEN, PluginHealthState.INCOMPATIBLE -> MaterialTheme.colorScheme.error
        PluginHealthState.DISABLED -> MaterialTheme.colorScheme.outline
    }
    val trustText = when (plugin.trustLevel) {
        PluginTrustLevel.OFFICIAL -> "官方"
        PluginTrustLevel.VERIFIED -> "认证"
        PluginTrustLevel.LOCAL -> "本地"
    }
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Extension, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
                Box(
                    modifier = Modifier
                        .size(11.dp)
                        .align(Alignment.BottomEnd)
                        .clip(CircleShape)
                        .background(dotColor)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = plugin.manifest.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Text(
                            text = trustText,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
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
                if (plugin.hasInternetPermission || plugin.circuitOpen || plugin.healthState == PluginHealthState.INACTIVE_LSPOSED) {
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (plugin.hasInternetPermission) {
                            BadgeText("⚠ 联网权限", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                        }
                        if (plugin.circuitOpen) {
                            BadgeText("解析已熔断", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                        }
                        if (plugin.healthState == PluginHealthState.INACTIVE_LSPOSED) {
                            BadgeText("未在 LSPosed 激活", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                        }
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = plugin.enabled && plugin.trustConfirmed,
                onCheckedChange = onToggle,
                enabled = plugin.protocolCompatible
            )
        }
    }
}

@Composable
private fun BadgeText(text: String, bg: Color, fg: Color) {
    Surface(shape = RoundedCornerShape(4.dp), color = bg) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun BrowsePluginsTab(
    catalog: List<PluginRepoClient.CatalogPlugin>,
    installed: List<InstalledPlugin>,
    installedTargets: Set<String>,
    isLoading: Boolean,
    errors: List<String>,
    searchQuery: String,
    filter: BrowseFilter,
    isDownloading: Boolean,
    onSearchChange: (String) -> Unit,
    onFilterChange: (BrowseFilter) -> Unit,
    onInstall: (com.melonhu.indexrecord.plugin.RemotePluginEntry) -> Unit,
    onRefresh: () -> Unit
) {
    val installedById = remember(installed) { installed.associateBy { it.pluginId } }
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
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text("搜索平台、插件名或包名") },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                FilterChip(selected = filter == BrowseFilter.ALL, onClick = { onFilterChange(BrowseFilter.ALL) }, label = { Text("全部") })
            }
            item {
                FilterChip(selected = filter == BrowseFilter.RECOMMENDED, onClick = { onFilterChange(BrowseFilter.RECOMMENDED) }, label = { Text("已装应用推荐") })
            }
            item {
                FilterChip(selected = filter == BrowseFilter.OFFICIAL, onClick = { onFilterChange(BrowseFilter.OFFICIAL) }, label = { Text("官方") })
            }
            item {
                FilterChip(selected = filter == BrowseFilter.COMMUNITY, onClick = { onFilterChange(BrowseFilter.COMMUNITY) }, label = { Text("社区") })
            }
        }

        if (errors.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(10.dp)
                ) {
                    Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(8.dp))
                    Text(errors.joinToString("\n"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = onRefresh) { Text("重试") }
                }
            }
        }

        if (isLoading && catalog.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (filtered.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text("暂无匹配的远程插件，可尝试刷新或添加自定义仓库源", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(filtered, key = { "${it.source.id}:${it.entry.pluginId}" }) { item ->
                    val entry = item.entry
                    val local = installedById[entry.pluginId]
                    val hasUpdate = local != null && entry.latestVersion.versionCode > local.versionCode
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(14.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(entry.name, style = MaterialTheme.typography.titleSmall)
                                    Text("v${entry.latestVersion.versionName}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(entry.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                                Text(
                                    "来源：${item.source.name} · 作者：${entry.author}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            when {
                                local == null -> Button(enabled = !isDownloading, onClick = { onInstall(entry) }) {
                                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("安装")
                                }
                                hasUpdate -> Button(enabled = !isDownloading, onClick = { onInstall(entry) }) { Text("更新") }
                                else -> OutlinedButton(enabled = false, onClick = {}) { Text("已安装") }
                            }
                        }
                    }
                }
            }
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
        title = { Text("插件仓库源管理") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                sources.forEach { source ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(source.name, style = MaterialTheme.typography.bodyMedium)
                            Text(source.url, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    label = { Text("源名称（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("index.json 地址 (https://...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = {
                        if (url.isNotBlank()) {
                            onAdd(name, url)
                            name = ""
                            url = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("添加仓库源")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        }
    )
}
