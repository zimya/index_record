package com.melonhu.indexrecord.plugin

import com.google.gson.Gson

object PluginManifestCodec {
    private val gson = Gson()
    private val HEX_COLOR_REGEX = Regex("^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")
    private val VALID_ROLES = setOf("PRIMARY", "SECONDARY")
    private val VALID_LAYOUTS = setOf("standard", "qa_question", "subject_collection", "forum_thread")
    private val VALID_HOME_GROUP_KINDS = setOf("", "ANSWERS", "COLLECTION_ITEMS", "INTERESTS")
    private val VALID_PIPELINE_MODES = setOf("RAW_AND_PARSER", "CANONICAL_DIRECT", "HYBRID")
    private val VALID_INTEGRATION_MODES = setOf("XPOSED_MODULE", "NATIVE_HOST_APP")
    internal val BLOCKED_DEEP_LINK_SCHEMES = setOf(
        "file", "content", "intent", "javascript", "data", "vbscript", "android-app"
    )
    private val IMAGE_HOST_SUFFIX_REGEX = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+$")

    private fun isValidImageHostSuffix(suffix: String): Boolean =
        suffix.length <= 253 && IMAGE_HOST_SUFFIX_REGEX.matches(suffix)

    private fun isSafeHttpHeaderValue(value: String): Boolean =
        value.isNotEmpty() && value.all { ch -> ch in ' '..'~' }

    sealed interface DecodeResult {
        data class Valid(val manifest: PluginManifest) : DecodeResult
        data class Invalid(val errors: List<String>) : DecodeResult
    }

    fun decodeAndValidate(json: String, expectedPackageName: String? = null): DecodeResult {
        val manifest = try {
            gson.fromJson(json, PluginManifest::class.java)
        } catch (e: Exception) {
            return DecodeResult.Invalid(listOf("Invalid manifest JSON: ${e.message ?: e.javaClass.simpleName}"))
        } ?: return DecodeResult.Invalid(listOf("Empty manifest JSON"))

        return try {
            val errors = validate(manifest, expectedPackageName)
            if (errors.isEmpty()) {
                DecodeResult.Valid(sanitize(manifest))
            } else {
                DecodeResult.Invalid(errors)
            }
        } catch (e: Exception) {
            DecodeResult.Invalid(listOf("Malformed manifest structure: ${e.message ?: e.javaClass.simpleName}"))
        }
    }

    @Suppress("USELESS_ELVIS", "SENSELESS_COMPARISON")
    fun validate(manifest: PluginManifest, expectedPackageName: String? = null): List<String> {
        val errors = mutableListOf<String>()
        if (manifest.schemaVersion < 1) {
            errors += "Unsupported schemaVersion: ${manifest.schemaVersion}"
        }
        if (manifest.protocolVersion < 1) {
            errors += "Invalid protocolVersion: ${manifest.protocolVersion}"
        }
        if (manifest.minHostVersionCode < 1) {
            errors += "Invalid minHostVersionCode: ${manifest.minHostVersionCode}"
        }
        val pluginId = manifest.pluginId ?: ""
        if (!PluginProtocol.SAFE_PLUGIN_ID_REGEX.matches(pluginId)) {
            errors += "Invalid pluginId: '$pluginId'"
        }
        if (expectedPackageName != null && pluginId != expectedPackageName) {
            errors += "pluginId '$pluginId' does not match package '$expectedPackageName'"
        }
        if ((manifest.name ?: "").isBlank()) {
            errors += "Manifest name is blank"
        }
        val caps = manifest.capabilities
        val isNativeHostApp = (caps?.integrationMode ?: "").trim().equals("NATIVE_HOST_APP", ignoreCase = true)
        if (caps != null) {
            val integrationMode = (caps.integrationMode ?: "").trim().uppercase()
            if (integrationMode.isNotBlank() && integrationMode !in VALID_INTEGRATION_MODES) {
                errors += "Invalid capabilities.integrationMode: '$integrationMode'"
            }
            val mode = (caps.pipelineMode ?: "").trim().uppercase()
            if (mode.isNotBlank() && mode !in VALID_PIPELINE_MODES) {
                errors += "Invalid capabilities.pipelineMode: '$mode'"
            }
        }
        val platforms = manifest.platforms ?: emptyList()
        if (platforms.isEmpty()) {
            errors += "Manifest must declare at least one platform"
        }
        val seenPlatforms = HashSet<String>()
        for (platform in platforms) {
            if (platform == null) {
                errors += "Manifest contains null platform entry"
                continue
            }
            val platformId = platform.platformId ?: ""
            if (!PluginProtocol.SAFE_PLATFORM_ID_REGEX.matches(platformId)) {
                errors += "Invalid platformId: '$platformId'"
            } else if (!seenPlatforms.add(platformId)) {
                errors += "Duplicate platformId: '$platformId'"
            }
            if ((platform.displayName ?: "").isBlank()) {
                errors += "Platform '$platformId' displayName is blank"
            }
            validateOptionalColor(platform.brandColor, "Platform '$platformId' brandColor", errors)
            validateOptionalColor(platform.badgeBgColor, "Platform '$platformId' badgeBgColor", errors)
            validateOptionalColor(platform.badgeTextColor, "Platform '$platformId' badgeTextColor", errors)

            val targets = platform.targetPackages ?: emptyList()
            if (targets.isEmpty()) {
                errors += "Platform '$platformId' must declare at least one targetPackage"
            }
            for (target in targets) {
                if (target == null) {
                    errors += "Platform '$platformId' contains null targetPackage"
                    continue
                }
                val pkg = target.packageName ?: ""
                if (!PluginProtocol.SAFE_PACKAGE_REGEX.matches(pkg)) {
                    errors += "Invalid targetPackage: '$pkg'"
                } else if (PluginProtocol.isBlockedTargetPackage(pkg)) {
                    errors += "Blocked targetPackage: '$pkg'"
                } else if (isNativeHostApp && pluginId.isNotBlank() && pkg != pluginId) {
                    errors += "NATIVE_HOST_APP '$pluginId' can only target its own package, found '$pkg'"
                }
            }
            val recordTypes = platform.recordTypes ?: emptyList()
            if (recordTypes.isEmpty()) {
                errors += "Platform '$platformId' must declare at least one recordType"
            }
            val seenTypes = HashSet<String>()
            for (rt in recordTypes) {
                if (rt == null) {
                    errors += "Platform '$platformId' contains null recordType"
                    continue
                }
                val type = (rt.type ?: "").trim()
                if (type.isBlank()) {
                    errors += "Platform '$platformId' contains blank recordType"
                } else if (!seenTypes.add(type)) {
                    errors += "Platform '$platformId' contains duplicate recordType '$type'"
                }
                val role = (rt.role ?: "SECONDARY").trim().uppercase()
                if (role !in VALID_ROLES) {
                    errors += "Platform '$platformId' recordType '$type' has invalid role '$role'"
                }
                val layout = (rt.layoutTemplate ?: "standard").trim().lowercase()
                if (layout !in VALID_LAYOUTS) {
                    errors += "Platform '$platformId' recordType '$type' has invalid layoutTemplate '$layout'"
                }
                val groupKind = (rt.homeGroupKind ?: "").trim().uppercase()
                if (groupKind !in VALID_HOME_GROUP_KINDS) {
                    errors += "Platform '$platformId' recordType '$type' has invalid homeGroupKind '$groupKind'"
                }
            }
        }
        return errors
    }

    private fun validateOptionalColor(color: String?, fieldLabel: String, errors: MutableList<String>) {
        val trimmed = color?.trim().orEmpty()
        if (trimmed.isNotEmpty() && !HEX_COLOR_REGEX.matches(trimmed)) {
            errors += "$fieldLabel is not a valid #RRGGBB/#AARRGGBB hex color: '$trimmed'"
        }
    }

    @Suppress("USELESS_ELVIS")
    private fun sanitize(manifest: PluginManifest): PluginManifest {
        val cleanPlatforms = (manifest.platforms ?: emptyList()).mapNotNull { p ->
            if (p == null) return@mapNotNull null
            val cleanRules = (p.imageRules ?: emptyList()).mapNotNull { rule ->
                if (rule == null) return@mapNotNull null
                val suffix = (rule.hostSuffix ?: "").trim().lowercase().removePrefix(".")
                if (!isValidImageHostSuffix(suffix)) return@mapNotNull null
                val safeHeaders = (rule.headers ?: emptyMap()).filter { (key, value) ->
                    key != null && value != null &&
                        PluginProtocol.ALLOWED_IMAGE_HEADER_KEYS.any { it.equals(key, ignoreCase = true) } &&
                        isSafeHttpHeaderValue(value)
                }
                rule.copy(hostSuffix = suffix, headers = safeHeaders)
            }
            val cleanSchemes = (p.deepLinkSchemes ?: emptyList())
                .mapNotNull { it?.trim()?.lowercase() }
                .filter { it.matches(Regex("^[a-z][a-z0-9+.-]*$")) && it !in BLOCKED_DEEP_LINK_SCHEMES }
                .ifEmpty { listOf("https", "http") }
            val cleanTargets = (p.targetPackages ?: emptyList()).filterNotNull()
            val cleanRecordTypes = (p.recordTypes ?: emptyList()).mapNotNull { rt ->
                rt?.copy(
                    labelI18n = rt.labelI18n ?: emptyMap(),
                    role = (rt.role ?: RecordRole.SECONDARY.name).trim().uppercase(),
                    layoutTemplate = (rt.layoutTemplate ?: "standard").trim().lowercase(),
                    homeGroupKind = (rt.homeGroupKind ?: "").trim().uppercase()
                )
            }
            p.copy(
                displayNameI18n = p.displayNameI18n ?: emptyMap(),
                targetPackages = cleanTargets,
                recordTypes = cleanRecordTypes,
                relatedFilterTabs = (p.relatedFilterTabs ?: emptyList()).filterNotNull(),
                imageRules = cleanRules,
                deepLinkSchemes = cleanSchemes,
                defaultPackage = (p.defaultPackage ?: "").ifBlank { cleanTargets.firstOrNull()?.packageName.orEmpty() }
            )
        }
        return manifest.copy(
            nameI18n = manifest.nameI18n ?: emptyMap(),
            capabilities = manifest.capabilities ?: PluginCapabilities(),
            platforms = cleanPlatforms,
            settings = (manifest.settings ?: emptyList()).mapNotNull { s ->
                s?.copy(
                    titleI18n = s.titleI18n ?: emptyMap(),
                    options = (s.options ?: emptyList()).filterNotNull()
                )
            }
        )
    }

    fun encode(manifest: PluginManifest): String = gson.toJson(manifest)
}
