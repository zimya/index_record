package com.melonhu.indexrecord.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import com.melonhu.indexrecord.plugin.PluginPreferencesStore
import com.melonhu.indexrecord.viewmodel.SettingsViewModel

@Composable
internal fun RecordSettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit
) {
    val plugins by PluginDiscoveryManager.plugins.collectAsState()
    val settingsVersion by PluginDiscoveryManager.settingsVersion.collectAsState()
    val configurable = plugins.filter { it.enabled && it.trustConfirmed && it.manifest.settings.isNotEmpty() }

    SettingsSubPageScaffold(
        title = stringResource(R.string.settings_section_record),
        onBack = onBack
    ) {
        if (configurable.isEmpty()) {
            Text(
                text = "暂无已启用的可配置采集插件。安装并启用包含记录模式设置的插件后，选项将自动显示在此处。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
            return@SettingsSubPageScaffold
        }

        for (plugin in configurable) {
            for (setting in plugin.manifest.settings) {
                if (setting.options.isEmpty()) continue
                val current = androidx.compose.runtime.remember(plugin.pluginId, setting.key, settingsVersion) {
                    PluginPreferencesStore.getPluginSetting(plugin.pluginId, setting.key, setting.defaultValue)
                }
                val selected = setting.options.firstOrNull { it.value == current } ?: setting.options.first()
                SettingsDropdownRow(
                    title = "${plugin.manifest.name} · ${setting.title.ifBlank { setting.key }}",
                    selected = selected,
                    options = setting.options,
                    label = { it.label.ifBlank { it.value } },
                    onSelect = { opt ->
                        PluginDiscoveryManager.setPluginSetting(plugin.pluginId, setting.key, opt.value)
                    }
                )
            }
        }
    }
}
