package com.melonhu.indexrecord.plugin

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException

object PluginManifestCodec {
    private val gson = Gson()

    sealed interface DecodeResult {
        data class Valid(val manifest: PluginManifest) : DecodeResult
        data class Invalid(val errors: List<String>) : DecodeResult
    }

    fun decodeAndValidate(json: String, expectedPackageName: String? = null): DecodeResult {
        val manifest = try {
            gson.fromJson(json, PluginManifest::class.java)
        } catch (e: JsonSyntaxException) {
            return DecodeResult.Invalid(listOf("Invalid manifest JSON: ${e.message}"))
        } ?: return DecodeResult.Invalid(listOf("Empty manifest JSON"))

        val errors = validate(manifest, expectedPackageName)
        return if (errors.isEmpty()) {
            DecodeResult.Valid(sanitize(manifest))
        } else {
            DecodeResult.Invalid(errors)
        }
    }

    fun validate(manifest: PluginManifest, expectedPackageName: String? = null): List<String> {
        val errors = mutableListOf<String>()
        if (manifest.schemaVersion < 1) {
            errors += "Unsupported schemaVersion: ${manifest.schemaVersion}"
        }
        if (!PluginProtocol.SAFE_PLUGIN_ID_REGEX.matches(manifest.pluginId)) {
            errors += "Invalid pluginId: '${manifest.pluginId}'"
        }
        if (expectedPackageName != null && manifest.pluginId != expectedPackageName) {
            errors += "pluginId '${manifest.pluginId}' does not match package '$expectedPackageName'"
        }
        if (manifest.name.isBlank()) {
            errors += "Manifest name is blank"
        }
        if (manifest.platforms.isEmpty()) {
            errors += "Manifest must declare at least one platform"
        }
        val seenPlatforms = HashSet<String>()
        for (platform in manifest.platforms) {
            if (!PluginProtocol.SAFE_PLATFORM_ID_REGEX.matches(platform.platformId)) {
                errors += "Invalid platformId: '${platform.platformId}'"
            } else if (!seenPlatforms.add(platform.platformId)) {
                errors += "Duplicate platformId: '${platform.platformId}'"
            }
            if (platform.displayName.isBlank()) {
                errors += "Platform '${platform.platformId}' displayName is blank"
            }
            if (platform.targetPackages.isEmpty()) {
                errors += "Platform '${platform.platformId}' must declare at least one targetPackage"
            }
            for (target in platform.targetPackages) {
                if (!PluginProtocol.SAFE_PACKAGE_REGEX.matches(target.packageName)) {
                    errors += "Invalid targetPackage: '${target.packageName}'"
                } else if (PluginProtocol.isBlockedTargetPackage(target.packageName)) {
                    errors += "Blocked targetPackage: '${target.packageName}'"
                }
            }
            if (platform.recordTypes.isEmpty()) {
                errors += "Platform '${platform.platformId}' must declare at least one recordType"
            }
            for (rt in platform.recordTypes) {
                if (rt.type.isBlank()) {
                    errors += "Platform '${platform.platformId}' contains blank recordType"
                }
            }
        }
        return errors
    }

    private fun sanitize(manifest: PluginManifest): PluginManifest {
        val cleanPlatforms = manifest.platforms.map { p ->
            val cleanRules = p.imageRules.mapNotNull { rule ->
                val suffix = rule.hostSuffix.trim().lowercase().removePrefix(".")
                if (suffix.isEmpty()) return@mapNotNull null
                val safeHeaders = rule.headers.filterKeys { key ->
                    PluginProtocol.ALLOWED_IMAGE_HEADER_KEYS.any { it.equals(key, ignoreCase = true) }
                }
                rule.copy(hostSuffix = suffix, headers = safeHeaders)
            }
            val cleanSchemes = p.deepLinkSchemes
                .map { it.trim().lowercase() }
                .filter { it.matches(Regex("^[a-z][a-z0-9+.-]*$")) }
                .ifEmpty { listOf("https", "http") }
            p.copy(
                imageRules = cleanRules,
                deepLinkSchemes = cleanSchemes,
                defaultPackage = p.defaultPackage.ifBlank { p.targetPackages.firstOrNull()?.packageName.orEmpty() }
            )
        }
        return manifest.copy(platforms = cleanPlatforms)
    }

    fun encode(manifest: PluginManifest): String = gson.toJson(manifest)
}
