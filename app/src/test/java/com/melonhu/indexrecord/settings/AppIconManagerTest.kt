package com.melonhu.indexrecord.settings

import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT as DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED as DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED as ENABLED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AppIconManagerTest {
    @Test
    fun manifestDeclaresExactlyOneDefaultLauncherAndAllPickerAliases() {
        val xml = File("src/main/AndroidManifest.xml")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml)
        val application = document.getElementsByTagName("application").item(0) as Element
        assertEquals("@mipmap/ic_launcher_christmas", application.getAttribute("android:icon"))
        assertEquals("@mipmap/ic_launcher_christmas", application.getAttribute("android:roundIcon"))
        val aliases = document.getElementsByTagName("activity-alias")
        val options = AppIcon.entries.associateBy { "." + it.alias }
        assertEquals(AppIcon.entries.size, options.size)
        val names = mutableSetOf<String>()
        for (index in 0 until aliases.length) {
            val entry = aliases.item(index) as Element
            val name = entry.getAttribute("android:name")
            val icon = options.getValue(name)
            assertTrue(names.add(name))
            assertEquals(".MainActivity", entry.getAttribute("android:targetActivity"))
            assertEquals("true", entry.getAttribute("android:exported"))
            assertEquals((icon == AppIconManager.DEFAULT).toString(), entry.getAttribute("android:enabled"))
            if (icon == AppIconManager.DEFAULT) {
                assertEquals("@mipmap/ic_launcher_christmas", entry.getAttribute("android:icon"))
                assertEquals("@mipmap/ic_launcher_christmas", entry.getAttribute("android:roundIcon"))
            }
            val category = entry.getElementsByTagName("category").item(0) as Element
            assertEquals("android.intent.category.LAUNCHER", category.getAttribute("android:name"))
        }
        assertEquals(options.keys, names)
    }

    @Test
    fun everySwitchKeepsAnEntryAvailableAndLeavesOnlyTheChosenIcon() {
        for (from in AppIcon.entries) {
            for (to in AppIcon.entries) {
                val state = AppIcon.entries.associateWith { DEFAULT }.toMutableMap()
                fun active(manifestDefault: AppIcon = AppIconManager.DEFAULT) = AppIcon.entries.filter {
                    state[it] == ENABLED || (state[it] == DEFAULT && it == manifestDefault)
                }
                state.putAll(AppIconManager.changes(from, state::getValue))
                assertEquals(listOf(from), active())
                val steps = AppIconManager.changes(to, state::getValue)
                if (from == to) assertTrue(steps.isEmpty())
                for ((icon, setting) in steps) {
                    state[icon] = setting
                    assertTrue(active().isNotEmpty())
                }
                assertEquals(listOf(to), active())
                if (to == AppIconManager.DEFAULT) {
                    assertTrue(state.values.all { it == DEFAULT })
                    assertEquals(listOf(AppIcon.CLASSIC), active(manifestDefault = AppIcon.CLASSIC))
                } else {
                    assertTrue(AppIcon.entries.filter { it != to }.all { state[it] == DISABLED })
                    assertEquals(listOf(to), active(manifestDefault = AppIcon.CLASSIC))
                }
            }
        }
    }
}
