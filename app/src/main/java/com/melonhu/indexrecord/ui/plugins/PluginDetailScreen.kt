package com.melonhu.indexrecord.ui.plugins

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginPreferencesStore
import com.melonhu.indexrecord.plugin.PluginTrustLevel
import com.melonhu.indexrecord.plugin.RuntimeStatusSource
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.home.HomePullRefreshBar
import com.melonhu.indexrecord.ui.settings.SettingsDropdownRow
import com.melonhu.indexrecord.ui.settings.SettingsSwitchRow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginDetailScreen(
    plugin: InstalledPlugin,
    installedTargetPackages: Set<String>,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    onConfirmTrust: () -> Unit,
    onToggleRootPull: (Boolean) -> Unit,
    onSettingChanged: (String, String) -> Unit,
    onResetCircuit: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenLsposed: () -> Unit,
    onUninstall: () -> Unit
) {
    var confirmUninstall by remember { mutableStateOf(false) }
    val rootModeEnabled by RecordSettings.rootModeEnabled.collectAsState()
    val pullState = rememberPullToRefreshState()
    val context = LocalContext.current

    val copyWithToast: (String, String) -> Unit = { label, value ->
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, context.getString(R.string.plugin_copied_toast, label), Toast.LENGTH_SHORT).show()
    }

    val trustLabel = when (plugin.trustLevel) {
        PluginTrustLevel.OFFICIAL -> stringResource(R.string.plugin_trust_official)
        PluginTrustLevel.VERIFIED -> stringResource(R.string.plugin_trust_verified)
        PluginTrustLevel.LOCAL -> stringResource(R.string.plugin_trust_local)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            DetailTopAppBar(
                title = stringResource(R.string.plugin_detail_title),
                onBack = onBack,
                actions = {
                    IconButton(onClick = { confirmUninstall = true }) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = stringResource(R.string.plugin_action_uninstall),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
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
                    isRefreshing = isRefreshing,
                    state = pullState,
                    onRefresh = onRefresh
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
            // 1. Expressive Hero Header Card
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        InstalledPluginIcon(
                            packageName = plugin.packageName,
                            versionCode = plugin.versionCode,
                            size = 64.dp,
                            cornerRadius = 18.dp
                        )
                        Spacer(Modifier.width(16.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = plugin.manifest.name,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ExpressivePill(
                                    text = trustLabel,
                                    containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                    contentColor = MaterialTheme.colorScheme.primary
                                )
                                if (plugin.isNativeHostApp) {
                                    ExpressivePill(
                                        text = stringResource(R.string.plugin_badge_native_integration),
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                Text(
                                    text = "v${plugin.versionName}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (plugin.manifest.author.isNotBlank()) {
                                    Text(
                                        text = "· ${plugin.manifest.author}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    if (plugin.manifest.description.isNotBlank()) {
                        Text(
                            text = plugin.manifest.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (!plugin.trustConfirmed && plugin.protocolCompatible) {
                            Button(
                                onClick = onConfirmTrust,
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(vertical = 12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Outlined.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.plugin_action_trust_and_enable))
                            }
                        } else {
                            Button(
                                onClick = onSyncNow,
                                enabled = plugin.trustConfirmed && plugin.protocolCompatible,
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(vertical = 12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.plugin_action_sync_now))
                            }
                        }
                        if (plugin.isNativeHostApp) {
                            FilledTonalButton(
                                onClick = {
                                    val launchIntent = context.packageManager.getLaunchIntentForPackage(plugin.packageName)
                                    if (launchIntent != null) {
                                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        context.startActivity(launchIntent)
                                    } else {
                                        Toast.makeText(context, context.getString(R.string.plugin_toast_no_launch_entry), Toast.LENGTH_SHORT).show()
                                    }
                                },
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(vertical = 12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.plugin_action_open_app))
                            }
                        } else {
                            FilledTonalButton(
                                onClick = onOpenLsposed,
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(vertical = 12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Outlined.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("LSPosed")
                            }
                        }
                    }
                }
            }

            // Optional Circuit Breaker / Error Alert Banner
            if (plugin.circuitOpen || plugin.lastError != null) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(
                                    if (plugin.circuitOpen) R.string.plugin_alert_circuit_open else R.string.plugin_alert_parse_error
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontWeight = FontWeight.SemiBold
                            )
                            plugin.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onResetCircuit,
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.plugin_action_reset))
                        }
                    }
                }
            }

            // 2. Scope / Native Integration Section
            DetailSectionGroup(
                title = stringResource(
                    if (plugin.isNativeHostApp) R.string.plugin_section_native else R.string.plugin_section_scope
                )
            ) {
                val statusSource = plugin.runtimeStatus.statusSource
                val (statusIcon, statusLabel, statusTint) = when {
                    plugin.isNativeHostApp && plugin.runtimeStatus.nativeIntegrated -> Triple(
                        Icons.Outlined.CheckCircle,
                        stringResource(R.string.plugin_status_active),
                        MaterialTheme.colorScheme.primary
                    )
                    plugin.isNativeHostApp -> Triple(
                        Icons.Outlined.WarningAmber,
                        stringResource(R.string.plugin_status_disabled),
                        MaterialTheme.colorScheme.error
                    )
                    statusSource == RuntimeStatusSource.ROOT_LSPOSED_DB && plugin.runtimeStatus.lsposedActive -> Triple(
                        Icons.Outlined.CheckCircle,
                        stringResource(R.string.plugin_status_active),
                        MaterialTheme.colorScheme.primary
                    )
                    statusSource == RuntimeStatusSource.ROOT_LSPOSED_DB -> Triple(
                        Icons.Outlined.WarningAmber,
                        stringResource(R.string.plugin_status_inactive),
                        MaterialTheme.colorScheme.error
                    )
                    else -> Triple(
                        Icons.Outlined.HourglassEmpty,
                        stringResource(R.string.plugin_status_unknown),
                        MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f).padding(end = 12.dp)
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = statusTint,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                text = plugin.runtimeStatus.frameworkName.ifBlank {
                                    if (plugin.isNativeHostApp) stringResource(R.string.plugin_badge_native_integration) else "LSPosed"
                                },
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            if (plugin.isNativeHostApp && !plugin.runtimeStatus.nativeIntegrated) {
                                Text(
                                    text = stringResource(R.string.plugin_native_enable_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else if (!plugin.isNativeHostApp && statusSource == RuntimeStatusSource.UNREACHABLE) {
                                Text(
                                    text = stringResource(
                                        if (rootModeEnabled) {
                                            R.string.plugin_lsposed_db_error
                                        } else {
                                            R.string.plugin_lsposed_root_hint
                                        }
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    ExpressivePill(
                        text = statusLabel,
                        containerColor = statusTint.copy(alpha = 0.12f),
                        contentColor = statusTint
                    )
                }

                val targets = plugin.manifest.platforms.flatMap { it.targetPackages }
                targets.forEach { target ->
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    )
                    val installed = target.packageName in installedTargetPackages
                    val scoped = target.packageName in plugin.runtimeStatus.activeScopes
                    val (pillText, pillBg, pillFg) = when {
                        !installed -> Triple(
                            stringResource(R.string.plugin_status_not_installed),
                            MaterialTheme.colorScheme.surfaceContainerHighest,
                            MaterialTheme.colorScheme.outline
                        )
                        plugin.isNativeHostApp -> if (plugin.runtimeStatus.nativeIntegrated) {
                            Triple(
                                stringResource(R.string.plugin_status_integrated),
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        } else {
                            Triple(
                                stringResource(R.string.plugin_status_disabled),
                                MaterialTheme.colorScheme.surfaceContainerHighest,
                                MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        statusSource == RuntimeStatusSource.ROOT_LSPOSED_DB && scoped -> Triple(
                            stringResource(R.string.plugin_status_scoped),
                            MaterialTheme.colorScheme.primaryContainer,
                            MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        statusSource == RuntimeStatusSource.ROOT_LSPOSED_DB -> Triple(
                            stringResource(R.string.plugin_status_unscoped),
                            MaterialTheme.colorScheme.surfaceContainerHighest,
                            MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        else -> Triple(
                            stringResource(R.string.plugin_action_installed),
                            MaterialTheme.colorScheme.surfaceContainerHighest,
                            MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = target.label.ifBlank { target.packageName },
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = target.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        ExpressivePill(text = pillText, containerColor = pillBg, contentColor = pillFg)
                    }
                }
            }

            // 3. Declarative Plugin Settings (when present)
            if (plugin.manifest.settings.isNotEmpty()) {
                DetailSectionGroup(title = stringResource(R.string.plugin_section_capture_settings)) {
                    plugin.manifest.settings.forEachIndexed { index, setting ->
                        if (index > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                            )
                        }
                        val currentVal = PluginPreferencesStore.getPluginSetting(
                            plugin.pluginId, setting.key, setting.defaultValue
                        )
                        if (setting.options.isNotEmpty()) {
                            val selectedOpt = setting.options.firstOrNull { it.value == currentVal }
                                ?: setting.options.first()
                            Box(modifier = Modifier.padding(horizontal = 4.dp)) {
                                SettingsDropdownRow(
                                    title = setting.title.ifBlank { setting.key },
                                    selected = selectedOpt,
                                    options = setting.options,
                                    label = { it.label.ifBlank { it.value } },
                                    onSelect = { onSettingChanged(setting.key, it.value) }
                                )
                            }
                        } else if (setting.type.equals("BOOLEAN", ignoreCase = true)) {
                            SettingsSwitchRow(
                                title = setting.title.ifBlank { setting.key },
                                description = null,
                                checked = currentVal.equals("true", ignoreCase = true),
                                onCheckedChange = { onSettingChanged(setting.key, it.toString()) },
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                        }
                    }
                }
            }

            // 4. Sync Policy
            DetailSectionGroup(title = stringResource(R.string.plugin_section_sync)) {
                val rootSupported = plugin.manifest.capabilities.rootPullSupported
                val canToggleRootPull = rootSupported && rootModeEnabled
                SettingsSwitchRow(
                    title = stringResource(R.string.plugin_root_pull_title),
                    description = stringResource(
                        when {
                            !rootSupported -> R.string.plugin_root_pull_desc_broadcast_only
                            !rootModeEnabled -> R.string.plugin_root_pull_desc_require_root
                            else -> R.string.plugin_root_pull_desc_enabled
                        }
                    ),
                    checked = plugin.rootPullAuthorized && canToggleRootPull,
                    enabled = canToggleRootPull,
                    onCheckedChange = onToggleRootPull,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }

            // 5. Compact Security & Info
            DetailSectionGroup(title = stringResource(R.string.plugin_section_info)) {
                InfoKeyValueRow(
                    label = stringResource(R.string.plugin_info_permissions),
                    trailing = {
                        val effectiveSensitive = if (plugin.isNativeHostApp) {
                            plugin.sensitivePermissions.filterNot { it == Manifest.permission.INTERNET }
                        } else {
                            plugin.sensitivePermissions
                        }
                        when {
                            effectiveSensitive.isNotEmpty() -> {
                                val label = if (!plugin.isNativeHostApp && plugin.hasInternetPermission && effectiveSensitive.size == 1) {
                                    stringResource(R.string.plugin_perm_internet)
                                } else {
                                    stringResource(R.string.plugin_perm_sensitive_count, effectiveSensitive.size)
                                }
                                ExpressivePill(
                                    text = label,
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            plugin.declaredPermissions.isNotEmpty() -> {
                                ExpressivePill(
                                    text = if (plugin.isNativeHostApp) {
                                        stringResource(R.string.plugin_perm_app_count, plugin.declaredPermissions.size)
                                    } else {
                                        stringResource(R.string.plugin_perm_normal_count, plugin.declaredPermissions.size)
                                    },
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            else -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.VerifiedUser,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.plugin_label_zero_permissions),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )
                val packageLabel = stringResource(R.string.plugin_info_package_name)
                InfoCopyRow(
                    label = packageLabel,
                    value = plugin.packageName,
                    onClick = { copyWithToast(packageLabel, plugin.packageName) }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )
                val shortSha = if (plugin.signingCertSha256.length > 20) {
                    "${plugin.signingCertSha256.take(11)}…${plugin.signingCertSha256.takeLast(8)}"
                } else {
                    plugin.signingCertSha256.ifBlank { stringResource(R.string.plugin_value_unknown) }
                }
                val sigFingerprintLabel = stringResource(R.string.plugin_info_signature_fingerprint)
                InfoCopyRow(
                    label = stringResource(R.string.plugin_info_signature),
                    value = shortSha,
                    monospace = true,
                    onClick = {
                        if (plugin.signingCertSha256.isNotBlank()) {
                            copyWithToast(sigFingerprintLabel, plugin.signingCertSha256)
                        }
                    }
                )
            }

            Spacer(Modifier.height(16.dp))
            }

            HomePullRefreshBar(
                state = pullState,
                isRefreshing = isRefreshing,
                loading = isRefreshing,
                syncFraction = null,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }

    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text(stringResource(R.string.plugin_uninstall_dialog_title, plugin.manifest.name)) },
            text = { Text(stringResource(R.string.plugin_uninstall_dialog_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmUninstall = false
                        onUninstall()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) { Text(stringResource(R.string.plugin_action_uninstall_short)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@Composable
private fun DetailSectionGroup(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun InfoKeyValueRow(
    label: String,
    trailing: @Composable () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        trailing()
    }
}

@Composable
private fun InfoCopyRow(
    label: String,
    value: String,
    monospace: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.width(16.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}

@Composable
internal fun ExpressivePill(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = containerColor
    ) {
        Text(
            text = text,
            color = contentColor,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}
