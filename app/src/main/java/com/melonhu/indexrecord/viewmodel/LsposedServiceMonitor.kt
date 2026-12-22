package com.melonhu.indexrecord.viewmodel

import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import com.melonhu.indexrecord.plugin.PluginHealthState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Aggregates LSPosed activation status across all installed plugins (since the main host app
 * itself is no longer an Xposed module in multi-plugin mode).
 */
object LsposedServiceMonitor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow<LsposedStatus>(LsposedStatus.Checking)
    val status: StateFlow<LsposedStatus> = _status.asStateFlow()

    fun init() {
        scope.launch {
            PluginDiscoveryManager.plugins.collect { plugins ->
                val enabled = plugins.filter { it.enabled && it.trustConfirmed && it.protocolCompatible }
                val activePlugins = enabled.filter { it.runtimeStatus.lsposedActive }
                val allScopes = activePlugins.flatMap { it.runtimeStatus.activeScopes }.distinct()
                val framework = activePlugins.firstOrNull()?.runtimeStatus?.frameworkName?.ifBlank { "LSPosed" } ?: "LSPosed"
                val version = activePlugins.firstOrNull()?.runtimeStatus?.frameworkVersion
                _status.value = when {
                    plugins.isEmpty() -> LsposedStatus.Inactive
                    activePlugins.isNotEmpty() -> LsposedStatus.Active(
                        frameworkName = "$framework (${activePlugins.size}/${enabled.size} 插件)",
                        frameworkVersion = version,
                        activeScopes = allScopes
                    )
                    enabled.any { it.healthState == PluginHealthState.ACTIVE } -> LsposedStatus.Active(
                        frameworkName = "插件已就绪 (${enabled.size} 个)",
                        frameworkVersion = null,
                        activeScopes = enabled.flatMap { it.manifest.allTargetPackages() }.distinct()
                    )
                    else -> LsposedStatus.Inactive
                }
            }
        }
    }

    suspend fun refresh() {
        PluginDiscoveryManager.refreshRuntimeStatuses()
    }
}
