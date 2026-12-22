package com.melonhu.indexrecord.ui.plugins

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginPreferencesStore
import com.melonhu.indexrecord.ui.settings.SettingsDropdownRow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginDetailScreen(
    plugin: InstalledPlugin,
    installedTargetPackages: Set<String>,
    onBack: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleRootPull: (Boolean) -> Unit,
    onSettingChanged: (String, String) -> Unit,
    onResetCircuit: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenLsposed: () -> Unit,
    onUninstall: () -> Unit
) {
    var confirmUninstall by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(plugin.manifest.name) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // 1. Overview & Enable
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("版本 v${plugin.versionName} (${plugin.versionCode})", style = MaterialTheme.typography.titleSmall)
                            Text("作者：${plugin.manifest.author.ifBlank { "未知" }} · 协议 v${plugin.manifest.protocolVersion}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = plugin.enabled && plugin.trustConfirmed,
                            onCheckedChange = onToggleEnabled,
                            enabled = plugin.protocolCompatible
                        )
                    }
                    if (plugin.manifest.description.isNotBlank()) {
                        Text(plugin.manifest.description, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onSyncNow, enabled = plugin.enabled && plugin.trustConfirmed) {
                            Text("立即同步")
                        }
                        OutlinedButton(onClick = { confirmUninstall = true }) {
                            Text("卸载插件")
                        }
                    }
                }
            }

            // 2. LSPosed Scope Status
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val statusTitle = when {
                        !plugin.runtimeStatus.reachable -> "LSPosed 状态未知（待唤醒插件查询）"
                        plugin.runtimeStatus.lsposedActive -> "LSPosed 已激活 (${plugin.runtimeStatus.frameworkName.ifBlank { "LSPosed" }})"
                        else -> "未在 LSPosed 中激活该插件"
                    }
                    Text(statusTitle, style = MaterialTheme.typography.titleSmall)
                    plugin.manifest.platforms.flatMap { it.targetPackages }.forEach { target ->
                        val installed = target.packageName in installedTargetPackages
                        val scoped = target.packageName in plugin.runtimeStatus.activeScopes
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(target.label.ifBlank { target.packageName }, style = MaterialTheme.typography.bodyMedium)
                                Text(target.packageName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(
                                text = when {
                                    scoped -> "已勾选作用域"
                                    !installed -> "目标应用未安装"
                                    else -> "未勾选"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (scoped) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(onClick = onOpenLsposed) {
                        Text("打开 LSPosed 管理器配置作用域")
                    }
                }
            }

            // 3. Declarative Plugin Settings
            if (plugin.manifest.settings.isNotEmpty()) {
                Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("采集与解析设置", style = MaterialTheme.typography.titleSmall)
                        plugin.manifest.settings.forEach { setting ->
                            val currentVal = PluginPreferencesStore.getPluginSetting(
                                plugin.pluginId, setting.key, setting.defaultValue
                            )
                            if (setting.options.isNotEmpty()) {
                                val selectedOpt = setting.options.firstOrNull { it.value == currentVal }
                                    ?: setting.options.first()
                                SettingsDropdownRow(
                                    title = setting.title.ifBlank { setting.key },
                                    selected = selectedOpt,
                                    options = setting.options,
                                    label = { it.label.ifBlank { it.value } },
                                    onSelect = { onSettingChanged(setting.key, it.value) }
                                )
                            } else if (setting.type.equals("BOOLEAN", ignoreCase = true)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(setting.title.ifBlank { setting.key }, style = MaterialTheme.typography.bodyMedium)
                                    Switch(
                                        checked = currentVal.equals("true", ignoreCase = true),
                                        onCheckedChange = { onSettingChanged(setting.key, it.toString()) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. Sync & Root Mode Policy
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("同步与 Root 模式", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "采集管线：${plugin.manifest.capabilities.pipelineMode}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("允许 Root 模式直拉队列", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (plugin.manifest.capabilities.rootPullSupported) {
                                    "开启后在全局 Root 模式下无需唤醒目标应用即可批量拉取"
                                } else {
                                    "该插件声明不支持 Root 直拉，将自动使用标准广播同步"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = plugin.rootPullAuthorized && plugin.manifest.capabilities.rootPullSupported,
                            onCheckedChange = onToggleRootPull,
                            enabled = plugin.manifest.capabilities.rootPullSupported
                        )
                    }
                }
            }

            // 5. Security & Circuit Breaker
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("安全审计与运行状态", style = MaterialTheme.typography.titleSmall)
                    Text("包名：${plugin.packageName}", style = MaterialTheme.typography.bodySmall)
                    Text("签名 SHA-256：${plugin.signingCertSha256}", style = MaterialTheme.typography.labelSmall)
                    Text(
                        if (plugin.declaredPermissions.isEmpty()) "声明权限：无（零权限安全）"
                        else "声明权限：${plugin.declaredPermissions.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (plugin.hasInternetPermission) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (plugin.circuitOpen || plugin.lastError != null) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            "解析器状态：${if (plugin.circuitOpen) "已熔断（连续失败 ${plugin.consecutiveFailures} 次）" else "最近错误"}",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                        plugin.lastError?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(onClick = onResetCircuit) { Text("重置熔断状态") }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text("卸载「${plugin.manifest.name}」？") },
            text = { Text("卸载插件仅停止后续采集，不会删除主应用中已存档的历史记录、快照与统计数据。") },
            confirmButton = {
                Button(onClick = {
                    confirmUninstall = false
                    onUninstall()
                }) { Text("前往卸载") }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) { Text("取消") }
            }
        )
    }
}
