package com.melonhu.indexrecord.update

import android.os.Build
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Asset names are hints only. Java-only APKs are usable on all ABIs. */
internal fun hasCompatibleNativeCode(apk: File, abis: Array<String> = Build.SUPPORTED_ABIS): Boolean = try {
    ZipFile(apk).use { zip ->
        if (zip.getEntry("AndroidManifest.xml") == null) return@use false
        var native = false
        for (entry in zip.entries()) {
            val path = entry.name
            if (!path.startsWith("lib/") || !path.endsWith(".so")) continue
            native = true
            if (path.substringAfter('/').substringBefore('/') in abis) return@use true
        }
        !native
    }
} catch (_: IOException) {
    false
}
