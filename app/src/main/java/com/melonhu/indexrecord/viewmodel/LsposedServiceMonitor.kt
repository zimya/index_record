package com.melonhu.indexrecord.viewmodel

import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Aggregates runtime activation status across all installed plugins (both LSPosed modules
 * and open-source apps that natively integrate Index Record support).
 */
object LsposedServiceMonitor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow<LsposedStatus>(LsposedStatus.Checking)
    val status: StateFlow<LsposedStatus> = _status.asStateFlow()

    fun init() {
        scope.launch {
            PluginDiscoveryManager.plugins.collect { plugins ->
                val eligible = plugins.filter { it.trustConfirmed && it.protocolCompatible }
                val activePlugins = eligible.filter { it.runtimeStatus.isActive }
                val activeXposed = activePlugins.filter { !it.isNativeHostApp }
                val activeNative = activePlugins.filter { it.isNativeHostApp }
                val nativeScopes = activeNative.flatMapTo(LinkedHashSet()) {
                    it.runtimeStatus.activeScopes.ifEmpty { it.manifest.allTargetPackages().toSet() }
                }
                val allScopes = activePlugins.flatMap {
                    it.runtimeStatus.activeScopes.ifEmpty { it.manifest.allTargetPackages().toSet() }
                }.distinct()

                _status.value = when {
                    plugins.isEmpty() -> LsposedStatus.Inactive()
                    activePlugins.isNotEmpty() -> {
                        val summaryLabel = when {
                            activeXposed.isNotEmpty() && activeNative.isNotEmpty() -> {
                                val fw = activeXposed.first().runtimeStatus.frameworkName.ifBlank { "LSPosed" }
                                "$fw + 原生适配 (${activePlugins.size}/${eligible.size})"
                            }
                            activeNative.isNotEmpty() -> "原生适配 (${activeNative.size}/${eligible.size})"
                            else -> {
                                val fw = activeXposed.first().runtimeStatus.frameworkName.ifBlank { "LSPosed" }
                                "$fw (${activePlugins.size}/${eligible.size} 插件)"
                            }
                        }
                        val version = activeXposed.firstOrNull()?.runtimeStatus?.frameworkVersion
                        LsposedStatus.Active(
                            frameworkName = summaryLabel,
                            frameworkVersion = version,
                            activeScopes = allScopes,
                            nativeScopes = nativeScopes
                        )
                    }
                    else -> LsposedStatus.Inactive(
                        nativeOnly = eligible.isNotEmpty() && eligible.all { it.isNativeHostApp }
                    )
                }
            }
        }
    }

    suspend fun refresh() {
        PluginDiscoveryManager.refreshRuntimeStatuses()
    }
}
