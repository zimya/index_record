package com.melonhu.indexrecord.plugin

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.settings.LocaleHelper
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * Handles remote plugin repository index fetching, ABI APK selection, SHA-256 verification,
 * local APK sideload preview, and installation (standard installer or optional Root pm install).
 */
object PluginRepoClient {
    private const val TAG = "PluginRepoClient"
    private const val PROXY_PREFIX = "https://proxy.melonhu.cn/"

    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    data class CatalogPlugin(
        val source: PluginRepoSource,
        val entry: RemotePluginEntry
    )

    data class SideloadPreview(
        val apkFile: File,
        val manifest: PluginManifest,
        val versionName: String,
        val versionCode: Long,
        val signingCertSha256: String,
        val declaredPermissions: List<String>,
        val hasInternetPermission: Boolean,
        val sensitivePermissions: List<String> = emptyList()
    )

    data class VerifiedDownload(
        val apkFile: File,
        val signingCertSha256: String
    )

    fun fetchAllEnabledRepos(sources: List<PluginRepoSource>): Pair<List<CatalogPlugin>, List<String>> {
        val plugins = ArrayList<CatalogPlugin>()
        val errors = ArrayList<String>()
        for (source in sources.filter { it.enabled }) {
            try {
                val index = fetchIndex(source.url)
                index.plugins.forEach { plugins.add(CatalogPlugin(source, it)) }
            } catch (e: Exception) {
                errors.add("${source.name}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return plugins to errors
    }

    fun fetchIndex(url: String): PluginRepoIndex {
        return try {
            fetchIndexDirect(url)
        } catch (directError: Exception) {
            if (url.startsWith("https://github.com/") || url.startsWith("https://raw.githubusercontent.com/")) {
                try {
                    fetchIndexDirect("$PROXY_PREFIX$url")
                } catch (_: Exception) {
                    throw directError
                }
            } else {
                throw directError
            }
        }
    }

    private fun fetchIndexDirect(url: String): PluginRepoIndex {
        val request = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
            .build()
        val body = client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IOException("Empty index response")
        }
        return gson.fromJson(body, PluginRepoIndex::class.java)
            ?: throw IOException("Invalid repository index JSON")
    }

    fun selectBestApk(
        apks: List<RemotePluginApk>,
        supportedAbis: Array<String> = Build.SUPPORTED_ABIS
    ): RemotePluginApk? {
        if (apks.isEmpty()) return null
        for (abi in supportedAbis) {
            apks.firstOrNull { it.abi.equals(abi, ignoreCase = true) }?.let { return it }
        }
        return apks.firstOrNull { it.abi.equals("universal", ignoreCase = true) }
            ?: apks.first()
    }

    fun downloadAndVerifyApk(
        context: Context,
        pluginId: String,
        apk: RemotePluginApk,
        expectedSigningCertSha256: String = "",
        useProxy: Boolean = false,
        onProgress: (Int) -> Unit = {},
        onVerifying: () -> Unit = {}
    ): VerifiedDownload {
        if (!PluginProtocol.SAFE_PLUGIN_ID_REGEX.matches(pluginId)) {
            throw IOException("Invalid pluginId: $pluginId")
        }
        val expectedSha = apk.sha256.trim()
        if (expectedSha.length != 64 || !expectedSha.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            throw IOException("Missing or invalid APK SHA-256 checksum")
        }
        val rawUrl = apk.downloadUrl.trim()
        if (!rawUrl.startsWith("https://")) {
            throw IOException("Plugin APK download URL must use https://")
        }

        val dir = File(context.cacheDir, "plugin_downloads").apply { mkdirs() }
        val target = File(dir, "${pluginId.replace('.', '_')}.apk")
        val canonicalRoot = dir.canonicalPath + File.separator
        if (!target.canonicalPath.startsWith(canonicalRoot)) {
            throw IOException("Unsafe download path for pluginId: $pluginId")
        }
        val temp = File(dir, "${target.name}.tmp")
        temp.delete()

        val finalUrl = if (useProxy && rawUrl.startsWith("https://github.com/")) {
            "$PROXY_PREFIX$rawUrl"
        } else {
            rawUrl
        }

        val request = Request.Builder().url(finalUrl).build()
        val digest = MessageDigest.getInstance("SHA-256")
        downloadClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("Empty APK body")
            val total = body.contentLength().takeIf { it > 0 } ?: apk.sizeBytes
            var downloaded = 0L
            var lastPct = -1
            body.byteStream().use { input ->
                temp.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        }

        onVerifying()
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        if (!actual.equals(expectedSha, ignoreCase = true)) {
            temp.delete()
            throw IOException("SHA-256 mismatch: expected $expectedSha, got $actual")
        }

        val actualCert = readArchiveSigningCertSha256(context, temp)
            ?: run {
                temp.delete()
                throw IOException("Cannot read APK signing certificate")
            }
        val normalizedExpectedCert = expectedSigningCertSha256.trim()
        if (normalizedExpectedCert.isNotEmpty() && !actualCert.equals(normalizedExpectedCert, ignoreCase = true)) {
            temp.delete()
            throw IOException("APK signing certificate mismatch")
        }

        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IOException("Cannot finalize downloaded APK")
        }
        return VerifiedDownload(apkFile = target, signingCertSha256 = actualCert)
    }

    @Suppress("DEPRECATION")
    private fun readArchiveSigningCertSha256(context: Context, apkFile: File): String? = runCatching {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        } ?: return null
        PluginDiscoveryManager.extractSigningCertSha256(pkgInfo)
    }.getOrNull()

    fun cleanupStaleSideloadApks(context: Context) {
        val dir = File(context.cacheDir, "plugin_sideload")
        if (!dir.exists() || !dir.isDirectory) return
        val cutoff = System.currentTimeMillis() - 15L * 60 * 1000L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("sideload_") && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun inspectLocalApk(context: Context, uri: Uri): Result<SideloadPreview> = runCatching {
        cleanupStaleSideloadApks(context)
        val dir = File(context.cacheDir, "plugin_sideload").apply { mkdirs() }
        val tempApk = File(dir, "sideload_${System.currentTimeMillis()}.apk")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tempApk.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("Cannot read selected APK file")

        val manifestJson = ZipFile(tempApk).use { zip ->
            val entry = zip.getEntry("assets/${PluginProtocol.DEFAULT_MANIFEST_ASSET}")
                ?: throw IOException("APK does not contain assets/${PluginProtocol.DEFAULT_MANIFEST_ASSET}")
            zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }

        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(tempApk.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(tempApk.absolutePath, flags)
        } ?: throw IOException("Cannot parse APK package info")

        val decoded = PluginManifestCodec.decodeAndValidate(manifestJson, expectedPackageName = pkgInfo.packageName)
        val manifest = when (decoded) {
            is PluginManifestCodec.DecodeResult.Valid -> decoded.manifest
            is PluginManifestCodec.DecodeResult.Invalid ->
                throw IOException("Invalid plugin manifest: ${decoded.errors.joinToString("; ")}")
        }

        val certSha256 = PluginDiscoveryManager.extractSigningCertSha256(pkgInfo).orEmpty()
        val permissions = pkgInfo.requestedPermissions?.toList().orEmpty()
        val sensitivePermissions = PluginDiscoveryManager.classifySensitivePermissions(pm, permissions)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            pkgInfo.versionCode.toLong()
        }

        SideloadPreview(
            apkFile = tempApk,
            manifest = manifest,
            versionName = pkgInfo.versionName.orEmpty(),
            versionCode = versionCode,
            signingCertSha256 = certSha256,
            declaredPermissions = permissions,
            hasInternetPermission = permissions.any { it == Manifest.permission.INTERNET },
            sensitivePermissions = sensitivePermissions
        )
    }

    @Suppress("DEPRECATION")
    fun launchSystemInstaller(
        context: Context,
        apkFile: File,
        onSessionError: ((String) -> Unit)? = null
    ): Result<Unit> = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val pm = context.packageManager
        val installPackageIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("", uri)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val viewApkIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        // 1. Only inspect dedicated ACTION_INSTALL_PACKAGE candidates (never ACTION_VIEW)
        //    so file managers such as Material Files are not misclassified as installers.
        if (launchPreferredHandler(context, pm, installPackageIntent)) {
            return@runCatching
        }

        // 2. Fall back to the built-in system package installer.
        for (baseIntent in listOf(installPackageIntent, viewApkIntent)) {
            val systemPkg = queryIntentActivitiesCompat(pm, baseIntent)
                .firstOrNull { isSystemResolve(it) }
                ?.activityInfo?.packageName
            if (!systemPkg.isNullOrBlank()) {
                val targeted = Intent(baseIntent).setPackage(systemPkg)
                if (runCatching { context.startActivity(targeted) }.isSuccess) {
                    return@runCatching
                }
            }
        }

        if (installPackageIntent.resolveActivity(pm) != null &&
            runCatching { context.startActivity(installPackageIntent) }.isSuccess
        ) {
            return@runCatching
        }

        // 3. Last-resort fallback: Android PackageInstaller session directly invoking the OS installer.
        installViaPackageInstallerSession(context, apkFile, onSessionError)
    }

    internal data class InstallerCandidate(
        val packageName: String,
        val isSystem: Boolean
    )

    internal sealed interface HandlerSelection {
        data class TargetPackage(val packageName: String) : HandlerSelection
        data class Chooser(
            val customPackages: List<String>,
            val systemPackages: List<String>
        ) : HandlerSelection
        data object None : HandlerSelection
    }

    internal fun selectPreferredHandler(
        defaultCandidate: InstallerCandidate?,
        candidates: List<InstallerCandidate>
    ): HandlerSelection {
        val validCandidates = candidates
            .filter { it.packageName.isNotBlank() && it.packageName != "android" }
            .distinctBy { it.packageName }

        val customPackages = validCandidates.filterNot { it.isSystem }.map { it.packageName }
        val systemPackages = validCandidates.filter { it.isSystem }.map { it.packageName }

        // 1. Honor a user-chosen third-party default when it is a valid dedicated handler.
        if (defaultCandidate != null &&
            defaultCandidate.packageName.isNotBlank() &&
            defaultCandidate.packageName != "android" &&
            !defaultCandidate.isSystem &&
            defaultCandidate.packageName in customPackages
        ) {
            return HandlerSelection.TargetPackage(defaultCandidate.packageName)
        }

        // 2. Prefer a third-party dedicated handler directly when unambiguous (works around
        //    OEM overrides and higher system intent-filter priorities such as ColorOS), or
        //    present an explicit chooser when multiple third-party handlers are installed.
        if (customPackages.size == 1) {
            return HandlerSelection.TargetPackage(customPackages.single())
        }
        if (customPackages.size > 1) {
            return HandlerSelection.Chooser(customPackages, systemPackages)
        }

        // 3. Fall back to a built-in system handler.
        val systemPkg = if (defaultCandidate != null &&
            defaultCandidate.isSystem &&
            defaultCandidate.packageName in systemPackages
        ) {
            defaultCandidate.packageName
        } else {
            systemPackages.firstOrNull()
        }
        return if (!systemPkg.isNullOrBlank()) {
            HandlerSelection.TargetPackage(systemPkg)
        } else {
            HandlerSelection.None
        }
    }

    private fun launchPreferredHandler(
        context: Context,
        pm: PackageManager,
        baseIntent: Intent
    ): Boolean {
        val defaultCandidate = toCandidate(resolveActivityCompat(pm, baseIntent))
        val candidates = queryIntentActivitiesCompat(pm, baseIntent).mapNotNull(::toCandidate)
        val selection = selectPreferredHandler(defaultCandidate, candidates)
        val launched = when (selection) {
            is HandlerSelection.TargetPackage ->
                runCatching { context.startActivity(Intent(baseIntent).setPackage(selection.packageName)) }.isSuccess
            is HandlerSelection.Chooser ->
                runCatching {
                    context.startActivity(
                        buildChooserIntent(baseIntent, selection.customPackages, selection.systemPackages)
                    )
                }.isSuccess
            HandlerSelection.None -> false
        }
        if (launched) return true

        // If the selected third-party handler or chooser failed to launch, fall back to a system handler.
        val fallbackSystemPkg = candidates
            .firstOrNull { it.isSystem && it.packageName.isNotBlank() && it.packageName != "android" }
            ?.packageName
        if (!fallbackSystemPkg.isNullOrBlank()) {
            return runCatching {
                context.startActivity(Intent(baseIntent).setPackage(fallbackSystemPkg))
            }.isSuccess
        }
        return false
    }

    private fun buildChooserIntent(
        baseIntent: Intent,
        customPackages: List<String>,
        systemPackages: List<String>
    ): Intent {
        val primary = Intent(baseIntent).setPackage(customPackages.first())
        val extras = (customPackages.drop(1) + systemPackages)
            .map { pkg -> Intent(baseIntent).setPackage(pkg) }
            .toTypedArray()
        return Intent.createChooser(primary, null).apply {
            if (extras.isNotEmpty()) {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, extras)
            }
            if (baseIntent.clipData != null) {
                clipData = baseIntent.clipData
            }
            if ((baseIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun toCandidate(resolve: ResolveInfo?): InstallerCandidate? {
        val pkg = resolve?.activityInfo?.packageName?.takeIf { it.isNotBlank() } ?: return null
        return InstallerCandidate(packageName = pkg, isSystem = isSystemResolve(resolve))
    }

    private fun isSystemResolve(resolve: ResolveInfo): Boolean {
        val flags = resolve.activityInfo?.applicationInfo?.flags ?: 0
        return (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
    }

    @Suppress("DEPRECATION")
    private fun resolveActivityCompat(pm: PackageManager, intent: Intent): ResolveInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun queryIntentActivitiesCompat(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrDefault(emptyList())

    @Suppress("DEPRECATION", "UnspecifiedRegisterReceiverFlag")
    private fun installViaPackageInstallerSession(
        context: Context,
        apkFile: File,
        onSessionError: ((String) -> Unit)?
    ) {
        val app = context.applicationContext
        val installer = app.packageManager.packageInstaller
        val size = apkFile.length()
        if (size <= 0L) throw IOException("APK file is empty")

        val action = "${app.packageName}.PLUGIN_PACKAGE_INSTALL.${UUID.randomUUID()}"
        val cleanedUp = AtomicBoolean(false)
        val mainHandler = Handler(Looper.getMainLooper())
        lateinit var receiver: BroadcastReceiver
        val cleanup = {
            if (cleanedUp.compareAndSet(false, true)) {
                runCatching { app.unregisterReceiver(receiver) }
            }
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val status = intent?.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    ?: PackageInstaller.STATUS_FAILURE
                when (status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent?.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            intent?.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                        if (confirmIntent != null) {
                            confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { app.startActivity(confirmIntent) }.onFailure { err ->
                                cleanup()
                                val localized = LocaleHelper.applyLanguage(app)
                                onSessionError?.invoke(err.message ?: localized.getString(R.string.plugin_err_confirm_launch_failed))
                            }
                        } else {
                            cleanup()
                            val localized = LocaleHelper.applyLanguage(app)
                            onSessionError?.invoke(localized.getString(R.string.plugin_err_confirm_intent_null))
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> {
                        cleanup()
                        PluginDiscoveryManager.refresh()
                    }
                    else -> {
                        cleanup()
                        if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                            val localized = LocaleHelper.applyLanguage(app)
                            val msg = intent?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                                ?.takeIf { it.isNotBlank() }
                                ?: localized.getString(R.string.plugin_err_status_code, status)
                            onSessionError?.invoke(msg)
                        }
                    }
                }
            }
        }

        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        mainHandler.postDelayed({ cleanup() }, 5 * 60 * 1000L)

        var session: PackageInstaller.Session? = null
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setSize(size)
            }
            val sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)
            session.openWrite("base.apk", 0L, size).use { output ->
                apkFile.inputStream().use { input -> input.copyTo(output) }
                session.fsync(output)
            }
            val callbackIntent = Intent(action).setPackage(app.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(app, sessionId, callbackIntent, flags)
            session.commit(pendingIntent.intentSender)
            session.close()
        } catch (e: Throwable) {
            cleanup()
            runCatching { session?.abandon() }
            throw e
        }
    }

    fun launchSystemUninstaller(context: Context, packageName: String) {
        val intent = Intent(Intent.ACTION_DELETE).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launchPreferredHandler(context, context.packageManager, intent)) {
            return
        }
        context.startActivity(intent)
    }

    fun installSilentlyWithRoot(apkFile: File): Boolean = runCatching {
        val size = apkFile.length()
        if (size <= 0L) return false
        val process = ProcessBuilder("su", "-c", "pm install -r -S $size")
            .redirectErrorStream(true)
            .start()
        try {
            process.outputStream.use { out ->
                apkFile.inputStream().use { input ->
                    input.copyTo(out)
                }
                out.flush()
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            val success = finished && process.exitValue() == 0 && output.contains("Success", ignoreCase = true)
            if (!success) {
                Log.w(TAG, "Root silent install failed (finished=$finished, output=${output.trim()})")
            }
            success
        } finally {
            process.destroyForcibly()
        }
    }.onFailure { err ->
        Log.w(TAG, "Root silent install threw exception", err)
    }.getOrDefault(false)

    fun uninstallSilentlyWithRoot(packageName: String): Boolean = runCatching {
        if (!PluginProtocol.SAFE_PACKAGE_REGEX.matches(packageName)) {
            Log.w(TAG, "Refusing Root uninstall for invalid package name: $packageName")
            return false
        }
        val process = ProcessBuilder("su", "-c", "pm uninstall $packageName")
            .redirectErrorStream(true)
            .start()
        try {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            val success = finished && process.exitValue() == 0 && output.contains("Success", ignoreCase = true)
            if (!success) {
                Log.w(TAG, "Root silent uninstall failed (finished=$finished, output=${output.trim()})")
            }
            success
        } finally {
            process.destroyForcibly()
        }
    }.onFailure { err ->
        Log.w(TAG, "Root silent uninstall threw exception", err)
    }.getOrDefault(false)
}
