package com.melonhu.indexrecord.plugin

import com.melonhu.indexrecord.plugin.PluginRepoClient.HandlerSelection
import com.melonhu.indexrecord.plugin.PluginRepoClient.InstallerCandidate
import org.junit.Assert.assertEquals
import org.junit.Test

class PluginInstallerResolutionTest {

    private val systemInstaller = InstallerCandidate("com.android.packageinstaller", isSystem = true)
    private val installerX = InstallerCandidate("com.rosan.installer.x.revived", isSystem = false)
    private val otherInstaller = InstallerCandidate("com.example.other.installer", isSystem = false)
    private val materialFiles = InstallerCandidate("me.zhanghai.android.files", isSystem = false)
    private val resolver = InstallerCandidate("android", isSystem = true)

    @Test
    fun selectsSingleThirdPartyHandlerEvenWhenSystemIsDefault() {
        val selection = PluginRepoClient.selectPreferredHandler(
            defaultCandidate = systemInstaller,
            candidates = listOf(systemInstaller, installerX)
        )
        assertEquals(HandlerSelection.TargetPackage(installerX.packageName), selection)
    }

    @Test
    fun ignoresThirdPartyDefaultOutsideDedicatedCandidates() {
        // Mirrors ColorOS where Material Files resolves for ACTION_VIEW but not ACTION_INSTALL_PACKAGE.
        val selection = PluginRepoClient.selectPreferredHandler(
            defaultCandidate = materialFiles,
            candidates = listOf(systemInstaller, installerX)
        )
        assertEquals(HandlerSelection.TargetPackage(installerX.packageName), selection)
    }

    @Test
    fun honorsUserChosenThirdPartyDefaultAmongMultipleThirdPartyHandlers() {
        val selection = PluginRepoClient.selectPreferredHandler(
            defaultCandidate = otherInstaller,
            candidates = listOf(systemInstaller, installerX, otherInstaller)
        )
        assertEquals(HandlerSelection.TargetPackage(otherInstaller.packageName), selection)
    }

    @Test
    fun showsChooserWhenMultipleThirdPartyHandlersExistWithoutThirdPartyDefault() {
        val selection = PluginRepoClient.selectPreferredHandler(
            defaultCandidate = resolver,
            candidates = listOf(systemInstaller, installerX, otherInstaller)
        )
        assertEquals(
            HandlerSelection.Chooser(
                customPackages = listOf(installerX.packageName, otherInstaller.packageName),
                systemPackages = listOf(systemInstaller.packageName)
            ),
            selection
        )
    }

    @Test
    fun deduplicatesMultipleActivitiesFromSameThirdPartyPackage() {
        val selection = PluginRepoClient.selectPreferredHandler(
            defaultCandidate = systemInstaller,
            candidates = listOf(systemInstaller, installerX, installerX.copy())
        )
        assertEquals(HandlerSelection.TargetPackage(installerX.packageName), selection)
    }

    @Test
    fun fallsBackToSystemHandlerWhenNoThirdPartyHandlerExists() {
        val selection = PluginRepoClient.selectPreferredHandler(
            defaultCandidate = systemInstaller,
            candidates = listOf(resolver, systemInstaller)
        )
        assertEquals(HandlerSelection.TargetPackage(systemInstaller.packageName), selection)
    }

    @Test
    fun returnsNoneWhenOnlyResolverOrEmptyCandidatesExist() {
        assertEquals(
            HandlerSelection.None,
            PluginRepoClient.selectPreferredHandler(defaultCandidate = resolver, candidates = listOf(resolver))
        )
        assertEquals(
            HandlerSelection.None,
            PluginRepoClient.selectPreferredHandler(defaultCandidate = null, candidates = emptyList())
        )
    }
}
