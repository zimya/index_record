package com.melonhu.indexrecord.sync

import android.content.Context
import android.util.Log
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.plugin.InstalledPlugin
import com.melonhu.indexrecord.plugin.PluginDiscoveryManager
import com.melonhu.indexrecord.plugin.PluginProtocol
import io.objectbox.BoxStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Multi-plugin Root queue syncer v2.
 * Pulls per-plugin isolated capture queues (`cache/index_record_queue/<pluginId>/`) through
 * a single interactive `su -M` session with symlink, UID ownership, and POSIX lock defenses.
 * Also supports legacy 4-segment root queue paths when `pluginId` is blank.
 */
object RootQueueSyncer {
    private const val TAG = "RootQueueSyncer"
    private const val QUEUE_DIR = PluginProtocol.QUEUE_DIR
    private const val PROBE_TIMEOUT_MS = 30_000L
    private const val SESSION_TIMEOUT_MS = 30_000L
    private const val BATCH_SIZE = 25
    private const val BATCH_FLUSH_BYTES = 1024 * 1024
    private const val DELETE_CHUNK_SIZE = 100
    private const val MAX_META_BYTES = 64 * 1024
    private const val MAX_BIN_BYTES = PluginProtocol.MAX_SINGLE_PAYLOAD_BYTES
    private const val MAX_STDERR_BYTES = 4096
    private const val MAX_LINE_BYTES = 64 * 1024

    private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9._]+$")
    private val SAFE_PLUGIN_REGEX = Regex("^[a-z0-9._-]+$")
    private val syncMutex = Mutex()
    private val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "root-queue-watchdog").apply { isDaemon = true }
    }

    enum class SyncFailure { COMMIT, TRANSFER }

    sealed interface SyncResult {
        data class Success(
            val pulled: Int,
            val deleted: Int,
            val skippedLocked: Int,
            val failure: SyncFailure? = null,
            val uncommitted: Int = 0
        ) : SyncResult {
            val incomplete: Boolean get() = failure != null

            fun retryMessage(context: Context): String = if (failure == SyncFailure.COMMIT) {
                context.getString(com.melonhu.indexrecord.R.string.sync_commit_failed, pulled, uncommitted)
            } else {
                context.getString(com.melonhu.indexrecord.R.string.sync_incomplete)
            }
        }

        data class RootUnavailable(val reason: String) : SyncResult
    }

    data class ScanTarget(
        val pkg: String,
        val pluginId: String = "",
        val expectedUid: Int? = null
    ) {
        val key: String get() = if (pluginId.isBlank()) pkg else "$pkg/$pluginId"
        val relativeQueueDir: String
            get() = if (pluginId.isBlank()) "$pkg/cache/$QUEUE_DIR" else "$pkg/cache/$QUEUE_DIR/$pluginId"
    }

    internal data class QueueEntryRef(val pkg: String, val token: String, val pluginId: String = "")
    internal data class ParsedQueuePath(val pkg: String, val token: String, val isMeta: Boolean, val pluginId: String = "")
    internal data class CapturedItem(
        val pkg: String,
        val token: String,
        val meta: CaptureQueue.Metadata,
        val payloadBytes: ByteArray,
        val pluginId: String = ""
    )

    private data class PendingMeta(val pkg: String, val pluginId: String, val token: String, val bytes: ByteArray)

    fun probeRoot(): Boolean {
        val process = try {
            ProcessBuilder("su", "-M", "-c", "id").start()
        } catch (e: Exception) {
            Log.w(TAG, "Root probe failed to start su", e)
            return false
        }
        val timedOut = AtomicBoolean(false)
        val timer = watchdog.schedule({
            timedOut.set(true)
            process.destroyForcibly()
        }, PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val stderr = startStderrDrain(process)
        return try {
            val output = process.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            val finished = process.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val exitCode = if (finished) process.exitValue() else -1
            val granted = finished && !timedOut.get() && exitCode == 0 && output.contains("uid=0")
            if (!granted) {
                Log.w(TAG, "Root probe denied (exit=$exitCode, timedOut=${timedOut.get()}, stderr=${stderr.text()})")
            }
            granted
        } catch (e: Exception) {
            Log.w(TAG, "Root probe failed", e)
            false
        } finally {
            timer.cancel(false)
            process.destroyForcibly()
        }
    }

    internal fun authorizedPlugins(active: List<InstalledPlugin>, onlyPluginId: String?): List<InstalledPlugin> =
        active.filter {
            (onlyPluginId == null || it.pluginId == onlyPluginId) &&
                it.manifest.capabilities.rootPullSupported && it.rootPullAuthorized
        }

    fun collectAuthorizedTargets(context: Context, onlyPluginId: String? = null): List<ScanTarget> {
        val pm = context.packageManager
        val targets = ArrayList<ScanTarget>()
        val missingUidPkgs = LinkedHashSet<String>()
        val pending = ArrayList<Pair<String, String>>()
        for (plugin in authorizedPlugins(DynamicPlatformRegistry.current.activePlugins, onlyPluginId)) {
            for (pkg in plugin.manifest.allTargetPackages()) {
                if (!PluginProtocol.SAFE_PACKAGE_REGEX.matches(pkg)) continue
                if (PluginProtocol.isBlockedTargetPackage(pkg)) continue
                val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                if (appInfo != null) {
                    targets.add(ScanTarget(pkg = pkg, pluginId = plugin.pluginId, expectedUid = appInfo.uid))
                } else {
                    missingUidPkgs.add(pkg)
                    pending.add(pkg to plugin.pluginId)
                }
            }
        }
        if (pending.isNotEmpty()) {
            val probedUids = probeInstalledPackageUids(context, missingUidPkgs)
            for ((pkg, pluginId) in pending) {
                if (pkg in probedUids) {
                    targets.add(ScanTarget(pkg = pkg, pluginId = pluginId, expectedUid = probedUids[pkg]))
                }
            }
        }
        return targets.distinctBy { it.key }
    }

    suspend fun syncAll(context: Context, store: BoxStore, onlyPluginId: String? = null): SyncResult {
        val dataRoot = File(context.applicationInfo.dataDir).parentFile
            ?: return SyncResult.RootUnavailable("Missing app data parent directory")
        val targets = collectAuthorizedTargets(context, onlyPluginId)
        val rawBox = store.boxFor(RawData::class.java)
        return syncTargets(
            dataRootPath = dataRoot.absolutePath,
            targets = targets,
            suCommand = listOf("su", "-M"),
            onCommitBatch = { items ->
                val toStore = ArrayList<Pair<RawData, QueueEntryRef>>()
                val committedRefs = ArrayList<QueueEntryRef>()
                for (item in items) {
                    val ref = QueueEntryRef(item.pkg, item.token, item.pluginId)
                    if (DiagnosticProtocol.isDiagnosticUrl(item.meta.url)) {
                        DiagnosticsRecorder.recordFrame(
                            item.meta.url,
                            String(item.payloadBytes, StandardCharsets.UTF_8)
                        )
                        committedRefs.add(ref)
                        continue
                    }
                    val hostApp = if (item.pluginId.isNotBlank()) item.pkg else item.meta.hostApp.ifBlank { item.pkg }
                    val resolvedPluginId = item.pluginId.ifBlank { item.meta.pluginId }
                    if (resolvedPluginId.isNotBlank() && hostApp.isNotBlank()) {
                        PluginDiscoveryManager.recordObservedScope(resolvedPluginId, hostApp)
                    }
                    val encoded = RawPayloadCodec.encodeWithMetadata(
                        bytes = item.payloadBytes,
                        contentType = item.meta.contentType,
                        hostApp = hostApp
                    )
                    if (encoded.text.isNotBlank()) {
                        toStore.add(
                            RawData(
                                eventId = java.util.UUID.randomUUID().toString(),
                                url = item.meta.url,
                                json = encoded.text,
                                hostApp = hostApp,
                                timestamp = item.meta.timestamp,
                                pluginId = resolvedPluginId.ifBlank { null },
                                contentType = item.meta.contentType.ifBlank { null },
                                payloadEncoding = encoded.encoding
                            ) to ref
                        )
                    } else {
                        // Commit empty/zero-byte payloads so they are deleted instead of re-pulled forever.
                        committedRefs.add(ref)
                    }
                }
                if (toStore.isNotEmpty()) {
                    rawBox.put(toStore.map { it.first })
                    toStore.forEach { (raw, _) -> DiagnosticsRecorder.recordReceived(raw.hostApp) }
                    toStore.forEach { committedRefs.add(it.second) }
                }
                committedRefs
            }
        )
    }

    fun probeInstalledPackages(context: Context, candidatePackages: Collection<String>): Set<String> =
        probeInstalledPackageUids(context, candidatePackages).keys

    private fun probeInstalledPackageUids(
        context: Context,
        candidatePackages: Collection<String>
    ): Map<String, Int?> {
        val safePkgs = candidatePackages
            .filter { PluginProtocol.SAFE_PACKAGE_REGEX.matches(it) && !PluginProtocol.isBlockedTargetPackage(it) }
            .distinct()
        if (safePkgs.isEmpty()) return emptyMap()
        val dataRoot = File(context.applicationInfo.dataDir).parentFile?.absolutePath?.trimEnd('/') ?: return emptyMap()
        val pkgArgs = safePkgs.joinToString(" ") { shellQuote(it) }
        val script = """
            DATA_ROOT=${shellQuote(dataRoot)}
            for pkg in $pkgArgs; do
              pdir="${'$'}DATA_ROOT/${'$'}pkg"
              if [ -d "${'$'}pdir" ] && [ ! -L "${'$'}pdir" ]; then
                uid=${'$'}(stat -c '%u' "${'$'}pdir" 2>/dev/null || true)
                echo "${'$'}pkg ${'$'}{uid:-_}"
              elif pm path "${'$'}pkg" >/dev/null 2>&1; then
                echo "${'$'}pkg _"
              fi
            done
        """.trimIndent()
        val process = try {
            ProcessBuilder("su", "-M", "-c", script).redirectErrorStream(true).start()
        } catch (_: Exception) {
            return emptyMap()
        }
        val timer = watchdog.schedule({ process.destroyForcibly() }, 8_000L, TimeUnit.MILLISECONDS)
        return try {
            val out = process.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            process.waitFor(8_000L, TimeUnit.MILLISECONDS)
            val result = HashMap<String, Int?>()
            for (line in out.lineSequence()) {
                val parts = line.trim().split(' ')
                if (parts.isNotEmpty() && parts[0].isNotBlank()) {
                    val uid = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 }
                    result[parts[0]] = uid
                }
            }
            result
        } catch (_: Exception) {
            emptyMap()
        } finally {
            timer.cancel(false)
            process.destroyForcibly()
        }
    }

    fun probeObservedHookDirs(context: Context): Map<String, Set<String>> {
        val dataRoot = File(context.applicationInfo.dataDir).parentFile ?: return emptyMap()
        val targets = collectAuthorizedTargets(context).filter(::isSafeTarget)
        if (targets.isEmpty()) return emptyMap()

        val minActiveEpochMs = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000L
        val specs = targets.joinToString(" ") { "${it.pkg}:${it.pluginId}" }
        val script = """
            DATA_ROOT=${shellQuote(dataRoot.absolutePath.trimEnd('/'))}
            QDIR='$QUEUE_DIR'
            for spec in $specs; do
              pkg="${'$'}{spec%%:*}"
              pid="${'$'}{spec#*:}"
              cdir="${'$'}DATA_ROOT/${'$'}pkg/cache"
              qroot="${'$'}cdir/${'$'}QDIR"
              d="${'$'}qroot/${'$'}pid"
              hb="${'$'}d/.hook_active"
              if [ -d "${'$'}d" ] && [ ! -L "${'$'}cdir" ] && [ ! -L "${'$'}qroot" ] && [ ! -L "${'$'}d" ] && [ -f "${'$'}hb" ] && [ ! -L "${'$'}hb" ]; then
                ts=${'$'}(cat "${'$'}hb" 2>/dev/null | tr -dc '0-9' | head -c 16)
                if [ -n "${'$'}ts" ]; then
                  echo "${'$'}pid ${'$'}pkg ${'$'}ts"
                fi
              fi
            done
        """.trimIndent()

        val process = try {
            ProcessBuilder("su", "-M", "-c", script).redirectErrorStream(true).start()
        } catch (_: Exception) {
            return emptyMap()
        }
        val timer = watchdog.schedule({ process.destroyForcibly() }, 8_000L, TimeUnit.MILLISECONDS)
        return try {
            val out = process.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            process.waitFor(8_000L, TimeUnit.MILLISECONDS)
            val result = HashMap<String, MutableSet<String>>()
            for (line in out.lineSequence()) {
                val parts = line.trim().split(' ')
                if (parts.size == 3 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                    val ts = parts[2].toLongOrNull() ?: continue
                    if (ts >= minActiveEpochMs) {
                        result.getOrPut(parts[0]) { LinkedHashSet() }.add(parts[1])
                    }
                }
            }
            result
        } catch (_: Exception) {
            emptyMap()
        } finally {
            timer.cancel(false)
            process.destroyForcibly()
        }
    }

    /** Backwards-compatible facade for legacy 4-segment queue tests. */
    internal suspend fun syncFromDataRoot(
        dataRootPath: String,
        packages: List<String>,
        suCommand: List<String>,
        timeoutMs: Long = SESSION_TIMEOUT_MS,
        logger: (String, Throwable?) -> Unit = ::defaultLog,
        onCommitBatch: (List<CapturedItem>) -> List<QueueEntryRef>
    ): SyncResult = syncTargets(
        dataRootPath = dataRootPath,
        targets = packages.map { ScanTarget(pkg = it) },
        suCommand = suCommand,
        timeoutMs = timeoutMs,
        logger = logger,
        onCommitBatch = onCommitBatch
    )

    internal suspend fun syncTargets(
        dataRootPath: String,
        targets: List<ScanTarget>,
        suCommand: List<String>,
        timeoutMs: Long = SESSION_TIMEOUT_MS,
        logger: (String, Throwable?) -> Unit = ::defaultLog,
        onCommitBatch: (List<CapturedItem>) -> List<QueueEntryRef>
    ): SyncResult = syncMutex.withLock {
        runSingleSession(dataRootPath, targets, suCommand, timeoutMs, logger, onCommitBatch)
    }

    private fun isSafeTarget(target: ScanTarget): Boolean {
        if (!SAFE_PACKAGE_REGEX.matches(target.pkg) || target.pkg.contains("..")) return false
        if (target.pluginId.isNotEmpty()) {
            if (!SAFE_PLUGIN_REGEX.matches(target.pluginId) || target.pluginId.contains("..")) return false
        }
        return true
    }

    private fun runSingleSession(
        dataRootPath: String,
        targets: List<ScanTarget>,
        suCommand: List<String>,
        timeoutMs: Long,
        logger: (String, Throwable?) -> Unit,
        onCommitBatch: (List<CapturedItem>) -> List<QueueEntryRef>
    ): SyncResult {
        val validTargets = targets.filter(::isSafeTarget).distinctBy { it.key }
        val targetsByKey = validTargets.associateBy { it.key }
        if (validTargets.isEmpty()) {
            return SyncResult.Success(pulled = 0, deleted = 0, skippedLocked = 0)
        }

        val process = try {
            ProcessBuilder(suCommand).start()
        } catch (e: Exception) {
            return SyncResult.RootUnavailable(e.message ?: "Cannot start su")
        }
        val timedOut = AtomicBoolean(false)
        val timer = watchdog.schedule({
            timedOut.set(true)
            process.destroyForcibly()
        }, timeoutMs, TimeUnit.MILLISECONDS)
        val stderr = startStderrDrain(process)

        val input = BufferedInputStream(process.inputStream, 64 * 1024)
        val output = BufferedOutputStream(process.outputStream, 16 * 1024)
        val normalizedRoot = dataRootPath.trimEnd('/')
        val quotedRoot = shellQuote(normalizedRoot)
        val targetSpecList = validTargets.joinToString(" ") { t ->
            "${t.pkg}:${t.pluginId}:${t.expectedUid?.toString() ?: ""}"
        }

        val startMs = System.nanoTime() / 1_000_000L
        var pulled = 0
        var deleted = 0
        var failure: SyncFailure? = null
        var uncommitted = 0
        var skippedLocked = 0

        try {
            // Phase 1: single scan across all (pkg, pluginId) queue dirs with symlink guards + lock check.
            writeCommand(
                output,
                """
                LC_ALL=C
                DATA_ROOT=$quotedRoot
                QDIR='$QUEUE_DIR'
                SPECS='$targetSpecList'
                echo IR_PHASE1
                NON_EMPTY=""
                for spec in ${'$'}SPECS; do
                  pkg="${'$'}{spec%%:*}"
                  rest="${'$'}{spec#*:}"
                  pid="${'$'}{rest%%:*}"
                  cdir="${'$'}DATA_ROOT/${'$'}pkg/cache"
                  qroot="${'$'}cdir/${'$'}QDIR"
                  if [ -n "${'$'}pid" ]; then
                    d="${'$'}qroot/${'$'}pid"
                    key="${'$'}pkg/${'$'}pid"
                    [ -d "${'$'}d" ] && [ ! -L "${'$'}cdir" ] && [ ! -L "${'$'}qroot" ] && [ ! -L "${'$'}d" ] || continue
                  else
                    d="${'$'}qroot"
                    key="${'$'}pkg"
                    [ -d "${'$'}d" ] && [ ! -L "${'$'}cdir" ] && [ ! -L "${'$'}qroot" ] || continue
                  fi
                  set -- "${'$'}d"/*.meta
                  [ -e "${'$'}1" ] || continue
                  NON_EMPTY="${'$'}NON_EMPTY ${'$'}key"
                done
                if [ -z "${'$'}NON_EMPTY" ]; then
                  echo IR_EMPTY
                else
                  echo IR_STAT_BEGIN
                  set --
                  for key in ${'$'}NON_EMPTY; do
                    case "${'$'}key" in
                      */*) l="${'$'}DATA_ROOT/${'$'}{key%%/*}/cache/${'$'}QDIR/${'$'}{key#*/}/.sync.lock" ;;
                      *) l="${'$'}DATA_ROOT/${'$'}key/cache/${'$'}QDIR/.sync.lock" ;;
                    esac
                    [ -f "${'$'}l" ] && [ ! -L "${'$'}l" ] && set -- "${'$'}@" "${'$'}l"
                  done
                  [ "${'$'}#" -gt 0 ] && stat -c '%d %i %n' "${'$'}@" 2>/dev/null || true
                  echo IR_STAT_END
                  echo IR_LOCKS_BEGIN
                  cat /proc/locks 2>/dev/null || true
                  echo IR_LOCKS_END
                  echo "IR_NON_EMPTY${'$'}NON_EMPTY"
                fi
                """.trimIndent()
            )

            val firstLine = readAsciiLine(input)
            if (firstLine != "IR_PHASE1") {
                val exit = waitForExit(process)
                val reason = stderr.text().ifBlank { "su exited with code $exit" }
                return SyncResult.RootUnavailable(reason)
            }

            val phase1Line = readAsciiLine(input)
            if (phase1Line == "IR_EMPTY") {
                sendExit(output)
                waitForExit(process)
                val elapsedMs = System.nanoTime() / 1_000_000L - startMs
                logger("Root sync complete: pulled=0 deleted=0 skippedLocked=0 elapsedMs=$elapsedMs", null)
                return SyncResult.Success(pulled = 0, deleted = 0, skippedLocked = 0)
            }
            if (phase1Line != "IR_STAT_BEGIN") {
                throw IOException("Unexpected phase 1 response: $phase1Line")
            }

            val lockKeys = parseStatLines(input, "IR_STAT_END", normalizedRoot, targetsByKey.keys)
            expectLine(input, "IR_LOCKS_BEGIN")
            val lockedKeys = parseLockedKeys(input, "IR_LOCKS_END")
            val nonEmptyLine = readAsciiLine(input).orEmpty()
            if (!nonEmptyLine.startsWith("IR_NON_EMPTY")) {
                throw IOException("Unexpected non-empty marker: $nonEmptyLine")
            }
            val nonEmptyKeys = nonEmptyLine
                .removePrefix("IR_NON_EMPTY")
                .trim()
                .split(' ')
                .filter { it in targetsByKey }

            val eligibleTargets = nonEmptyKeys.mapNotNull { key ->
                val lockKey = lockKeys[key]
                if (lockKey == null || lockKey !in lockedKeys) targetsByKey[key] else null
            }
            skippedLocked = nonEmptyKeys.size - eligibleTargets.size
            if (eligibleTargets.isEmpty()) {
                sendExit(output)
                waitForExit(process)
                return SyncResult.Success(pulled = 0, deleted = 0, skippedLocked = skippedLocked)
            }

            // Phase 2: re-verify non-symlink parent dirs, validate regular files + strict filenames + UID + size, stream tar.
            val eligibleSpecs = eligibleTargets.joinToString(" ") { t ->
                "${t.pkg}:${t.pluginId}:${t.expectedUid?.toString() ?: ""}"
            }
            writeCommand(
                output,
                """
                for spec in $eligibleSpecs; do
                  pkg="${'$'}{spec%%:*}"
                  rest="${'$'}{spec#*:}"
                  pid="${'$'}{rest%%:*}"
                  euid="${'$'}{rest#*:}"
                  cdir="${'$'}DATA_ROOT/${'$'}pkg/cache"
                  qroot="${'$'}cdir/${'$'}QDIR"
                  if [ -n "${'$'}pid" ]; then
                    rel="${'$'}pkg/cache/${'$'}QDIR/${'$'}pid"
                    d="${'$'}qroot/${'$'}pid"
                    [ ! -L "${'$'}cdir" ] && [ ! -L "${'$'}qroot" ] && [ ! -L "${'$'}d" ] || continue
                  else
                    rel="${'$'}pkg/cache/${'$'}QDIR"
                    d="${'$'}qroot"
                    [ ! -L "${'$'}cdir" ] && [ ! -L "${'$'}qroot" ] || continue
                  fi
                  for m in "${'$'}d"/*.meta; do
                    [ -f "${'$'}m" ] && [ ! -L "${'$'}m" ] || continue
                    mname="${'$'}{m##*/}"
                    case "${'$'}mname" in ''|-*|*[!A-Za-z0-9._-]*) continue ;; esac
                    b="${'$'}{m%.meta}.bin"
                    [ -f "${'$'}b" ] && [ ! -L "${'$'}b" ] || continue
                    bsize=${'$'}(wc -c < "${'$'}b" 2>/dev/null | tr -dc '0-9')
                    [ -n "${'$'}bsize" ] && [ "${'$'}bsize" -le $MAX_BIN_BYTES ] || continue
                    if [ -n "${'$'}euid" ]; then
                      muid=${'$'}(stat -c '%u' "${'$'}m" 2>/dev/null) || continue
                      buid=${'$'}(stat -c '%u' "${'$'}b" 2>/dev/null) || continue
                      [ "${'$'}muid" = "${'$'}euid" ] && [ "${'$'}buid" = "${'$'}euid" ] || continue
                    fi
                    echo "${'$'}rel/${'$'}mname"
                    echo "${'$'}rel/${'$'}{mname%.meta}.bin"
                  done
                done | {
                  if IFS= read -r first; then
                    echo IR_TAR
                    { echo "${'$'}first"; cat; } | tar -cf - -C "${'$'}DATA_ROOT" -T - 2>/dev/null
                    rc=${'$'}?
                    dd if=/dev/zero bs=512 count=2 2>/dev/null
                    echo "IR_DONE ${'$'}rc"
                  else
                    echo IR_NO_FILES
                  fi
                }
                """.trimIndent()
            )

            val committed = ArrayList<QueueEntryRef>()
            val transferMarker = readAsciiLine(input)
            if (transferMarker == "IR_TAR") {
                val transfer = consumeTarStream(
                    input = input,
                    allowedTargetKeys = targetsByKey.keys,
                    logger = logger,
                    onCommitBatch = onCommitBatch,
                    committedOut = committed,
                    onCommittedProgress = { count ->
                        pulled = count
                    }
                )
                failure = transfer.failure
                uncommitted = transfer.uncommitted
                pulled = transfer.pulled
            } else if (transferMarker != "IR_NO_FILES") {
                throw IOException("Unexpected phase 2 marker: $transferMarker")
            }

            // Phase 3: re-check POSIX locks and delete .meta first, then .bin.
            if (committed.isNotEmpty()) {
                val committedKeys = committed
                    .mapTo(LinkedHashSet()) { if (it.pluginId.isBlank()) it.pkg else "${it.pkg}/${it.pluginId}" }
                    .joinToString(" ")
                writeCommand(
                    output,
                    """
                    echo IR_DEL_STAT_BEGIN
                    set --
                    for key in $committedKeys; do
                      case "${'$'}key" in
                        */*) l="${'$'}DATA_ROOT/${'$'}{key%%/*}/cache/${'$'}QDIR/${'$'}{key#*/}/.sync.lock" ;;
                        *) l="${'$'}DATA_ROOT/${'$'}key/cache/${'$'}QDIR/.sync.lock" ;;
                      esac
                      [ -f "${'$'}l" ] && [ ! -L "${'$'}l" ] && set -- "${'$'}@" "${'$'}l"
                    done
                    [ "${'$'}#" -gt 0 ] && stat -c '%d %i %n' "${'$'}@" 2>/dev/null || true
                    echo IR_DEL_STAT_END
                    echo IR_DEL_LOCKS_BEGIN
                    cat /proc/locks 2>/dev/null || true
                    echo IR_DEL_LOCKS_END
                    """.trimIndent()
                )
                expectLine(input, "IR_DEL_STAT_BEGIN")
                val delLockKeys = parseStatLines(input, "IR_DEL_STAT_END", normalizedRoot, targetsByKey.keys)
                expectLine(input, "IR_DEL_LOCKS_BEGIN")
                val delLockedKeys = parseLockedKeys(input, "IR_DEL_LOCKS_END")

                val unlockedToDelete = committed.filter { ref ->
                    val key = if (ref.pluginId.isBlank()) ref.pkg else "${ref.pkg}/${ref.pluginId}"
                    val lockKey = delLockKeys[key]
                    lockKey == null || lockKey !in delLockedKeys
                }
                if (unlockedToDelete.isNotEmpty()) {
                    val script = buildString {
                        val groupedByDir = unlockedToDelete.groupBy { it.pkg to it.pluginId }
                        for ((dirKey, refs) in groupedByDir) {
                            val (pkg, pid) = dirKey
                            val cdir = "$normalizedRoot/$pkg/cache"
                            val qroot = "$cdir/$QUEUE_DIR"
                            val targetDir = if (pid.isBlank()) qroot else "$qroot/$pid"
                            val guard = if (pid.isBlank()) {
                                "[ ! -L ${shellQuote(cdir)} ] && [ ! -L ${shellQuote(qroot)} ]"
                            } else {
                                "[ ! -L ${shellQuote(cdir)} ] && [ ! -L ${shellQuote(qroot)} ] && [ ! -L ${shellQuote(targetDir)} ]"
                            }
                            append("if ").append(guard).append("; then\n")
                            for (suffix in listOf(".meta", ".bin")) {
                                refs.chunked(DELETE_CHUNK_SIZE).forEach { chunk ->
                                    append("  rm -f --")
                                    chunk.forEach { ref ->
                                        append(' ')
                                        append(shellQuote("$targetDir/${ref.token}$suffix"))
                                    }
                                    append(" 2>/dev/null || true\n")
                                }
                            }
                            append("fi\n")
                        }
                        append("echo IR_DELETED\n")
                    }
                    writeCommand(output, script)
                    expectLine(input, "IR_DELETED")
                    deleted = unlockedToDelete.size
                }
            }

            sendExit(output)
            waitForExit(process)
            val elapsedMs = System.nanoTime() / 1_000_000L - startMs
            logger("Root sync complete: pulled=$pulled deleted=$deleted skippedLocked=$skippedLocked elapsedMs=$elapsedMs", null)
            return SyncResult.Success(pulled, deleted, skippedLocked, failure, uncommitted)
        } catch (e: Exception) {
            logger("Root queue sync aborted (timedOut=${timedOut.get()}, stderr=${stderr.text()})", e)
            return if (pulled > 0) {
                SyncResult.Success(pulled, deleted, skippedLocked, failure ?: SyncFailure.TRANSFER, uncommitted)
            } else {
                SyncResult.RootUnavailable(e.message ?: "Root queue sync failed")
            }
        } finally {
            timer.cancel(false)
            try { output.close() } catch (_: Exception) {}
            try { input.close() } catch (_: Exception) {}
            process.destroyForcibly()
        }
    }

    internal data class TransferResult(
        val pulled: Int,
        val committed: List<QueueEntryRef>,
        val failure: SyncFailure?,
        val uncommitted: Int
    )

    internal fun consumeTarStream(
        input: BufferedInputStream,
        allowedTargetKeys: Set<String>,
        logger: (String, Throwable?) -> Unit = ::defaultLog,
        committedOut: MutableList<QueueEntryRef> = ArrayList(),
        onCommittedProgress: (Int) -> Unit = {},
        onCommitBatch: (List<CapturedItem>) -> List<QueueEntryRef>
    ): TransferResult {
        val reader = TarStreamReader(input, maxEntryBytes = MAX_BIN_BYTES)
        val committed = committedOut
        val pendingBatch = ArrayList<CapturedItem>(BATCH_SIZE)
        var pendingPayloadBytes = 0
        var pendingMeta: PendingMeta? = null
        var pulled = 0
        var commitFailed = false
        var received = 0

        fun flushBatch() {
            if (pendingBatch.isEmpty()) return
            try {
                val refs = onCommitBatch(pendingBatch)
                committed.addAll(refs)
                pulled += refs.size
                onCommittedProgress(pulled)
            } catch (e: Exception) {
                logger("Failed to commit pulled RawData batch; host files retained", e)
                commitFailed = true
            } finally {
                pendingBatch.clear()
                pendingPayloadBytes = 0
            }
        }

        while (true) {
            val tarEntry = reader.nextEntry() ?: break
            val parsedPath = parseQueuePath(tarEntry.name, allowedTargetKeys) ?: continue
            if (parsedPath.isMeta) {
                pendingMeta = if (tarEntry.bytes.size <= MAX_META_BYTES) {
                    PendingMeta(parsedPath.pkg, parsedPath.pluginId, parsedPath.token, tarEntry.bytes)
                } else {
                    null
                }
                continue
            }

            val meta = pendingMeta ?: continue
            if (meta.pkg != parsedPath.pkg || meta.pluginId != parsedPath.pluginId || meta.token != parsedPath.token) {
                continue
            }
            pendingMeta = null

            val metadata = try {
                CaptureQueue.parseMeta(meta.token, meta.bytes)
            } catch (e: IOException) {
                logger("Cannot read capture metadata; retained ${meta.pkg}/${meta.token}", e)
                continue
            }

            // Enforce directory pluginId == meta pluginId when present.
            if (meta.pluginId.isNotBlank() && metadata.pluginId.isNotBlank() && metadata.pluginId != meta.pluginId) {
                logger("PluginId mismatch (${metadata.pluginId} != ${meta.pluginId}); skipped ${meta.token}", null)
                continue
            }

            // Drain and count valid pairs after a failure without acknowledging any more files.
            received++
            if (commitFailed) continue
            pendingBatch.add(CapturedItem(meta.pkg, meta.token, metadata, tarEntry.bytes, meta.pluginId))
            pendingPayloadBytes += tarEntry.bytes.size
            if (pendingBatch.size >= BATCH_SIZE || pendingPayloadBytes >= BATCH_FLUSH_BYTES) {
                flushBatch()
            }
        }
        if (!commitFailed) {
            flushBatch()
        }

        val doneLine = reader.readSentinelLine()
        if (doneLine == null || !doneLine.startsWith("IR_DONE ")) {
            throw IOException("Missing tar completion marker: $doneLine")
        }
        val tarRc = doneLine.removePrefix("IR_DONE ").trim().toIntOrNull()
        if (tarRc != null && tarRc != 0) {
            logger("tar reported concurrent changes (rc=$tarRc); committed=${committed.size}", null)
        }
        val failure = when {
            commitFailed -> SyncFailure.COMMIT
            tarRc != 0 -> SyncFailure.TRANSFER
            else -> null
        }
        return TransferResult(pulled, committed, failure, received - pulled)
    }

    internal fun parseQueuePath(path: String, allowedTargetKeys: Set<String>): ParsedQueuePath? {
        val parts = path.split('/')
        val pkg: String
        val pluginId: String
        val name: String
        when (parts.size) {
            4 -> {
                pkg = parts[0]
                if (parts[1] != "cache" || parts[2] != QUEUE_DIR) return null
                if (pkg !in allowedTargetKeys) return null
                pluginId = ""
                name = parts[3]
            }
            5 -> {
                pkg = parts[0]
                if (parts[1] != "cache" || parts[2] != QUEUE_DIR) return null
                pluginId = parts[3]
                if ("$pkg/$pluginId" !in allowedTargetKeys) return null
                name = parts[4]
            }
            else -> return null
        }
        if (name.isEmpty() || name.contains('\\') || name.contains('\u0000')) {
            return null
        }
        return when {
            name.endsWith(".meta") -> {
                val token = name.removeSuffix(".meta")
                if (token.isEmpty() || token == "." || token == "..") null
                else ParsedQueuePath(pkg, token, isMeta = true, pluginId = pluginId)
            }
            name.endsWith(".bin") -> {
                val token = name.removeSuffix(".bin")
                if (token.isEmpty() || token == "." || token == "..") null
                else ParsedQueuePath(pkg, token, isMeta = false, pluginId = pluginId)
            }
            else -> null
        }
    }

    private fun defaultLog(message: String, error: Throwable?) {
        if (error != null) Log.w(TAG, message, error) else Log.i(TAG, message)
    }

    internal fun formatLockKey(deviceId: Long, inode: Long): String {
        val major = ((deviceId ushr 8) and 0xfffL) or ((deviceId ushr 32) and 0xfffL.inv())
        val minor = (deviceId and 0xffL) or ((deviceId ushr 12) and 0xfff00L)
        return String.format(Locale.ROOT, "%02x:%02x:%d", major, minor, inode)
    }

    internal fun parseLockedKeys(lines: List<String>): Set<String> {
        val locked = HashSet<String>()
        for (line in lines) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 6) continue
            val kind = parts[1]
            if (kind == "POSIX" || kind == "OFDLCK") {
                locked.add(parts[5])
            }
        }
        return locked
    }

    private fun parseLockedKeys(input: BufferedInputStream, endMarker: String): Set<String> {
        val lines = ArrayList<String>()
        while (true) {
            val line = readAsciiLine(input) ?: throw IOException("Unexpected EOF before $endMarker")
            if (line == endMarker) break
            lines.add(line)
        }
        return parseLockedKeys(lines)
    }

    private fun parseStatLines(
        input: BufferedInputStream,
        endMarker: String,
        normalizedRoot: String,
        allowedTargetKeys: Set<String>
    ): Map<String, String> {
        val result = HashMap<String, String>()
        val prefix = "$normalizedRoot/"
        val lockSuffix = "/.sync.lock"
        while (true) {
            val line = readAsciiLine(input) ?: throw IOException("Unexpected EOF before $endMarker")
            if (line == endMarker) break
            val s1 = line.indexOf(' ')
            if (s1 <= 0) continue
            val s2 = line.indexOf(' ', s1 + 1)
            if (s2 <= s1 + 1) continue
            val dev = line.substring(0, s1).toLongOrNull() ?: continue
            val inode = line.substring(s1 + 1, s2).toLongOrNull() ?: continue
            val path = line.substring(s2 + 1)
            if (!path.startsWith(prefix) || !path.endsWith(lockSuffix)) continue
            val rel = path.substring(prefix.length, path.length - lockSuffix.length)
            val segments = rel.split('/')
            val key = when {
                segments.size == 3 && segments[1] == "cache" && segments[2] == QUEUE_DIR -> segments[0]
                segments.size == 4 && segments[1] == "cache" && segments[2] == QUEUE_DIR -> "${segments[0]}/${segments[3]}"
                else -> continue
            }
            if (key in allowedTargetKeys) {
                result[key] = formatLockKey(dev, inode)
            }
        }
        return result
    }

    private fun expectLine(input: BufferedInputStream, expected: String) {
        val actual = readAsciiLine(input)
        if (actual != expected) {
            throw IOException("Expected '$expected', got '$actual'")
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            if (b == '\n'.code) return out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            out.write(b)
            if (out.size() > MAX_LINE_BYTES) throw IOException("Protocol line too long")
        }
    }

    private fun writeCommand(output: BufferedOutputStream, script: String) {
        output.write(script.toByteArray(StandardCharsets.UTF_8))
        if (!script.endsWith('\n')) output.write('\n'.code)
        output.flush()
    }

    private fun sendExit(output: BufferedOutputStream) {
        try {
            writeCommand(output, "exit\n")
        } catch (_: IOException) {}
    }

    private fun waitForExit(process: Process): Int = try {
        if (process.waitFor(2, TimeUnit.SECONDS)) process.exitValue() else -1
    } catch (_: Exception) {
        -1
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private class StderrBuffer {
        private val out = ByteArrayOutputStream()
        @Synchronized
        fun append(bytes: ByteArray, length: Int) {
            val remaining = MAX_STDERR_BYTES - out.size()
            if (remaining > 0) out.write(bytes, 0, minOf(length, remaining))
        }
        @Synchronized
        fun text(): String = out.toString(StandardCharsets.UTF_8.name()).trim()
    }

    private fun startStderrDrain(process: Process): StderrBuffer {
        val buffer = StderrBuffer()
        Thread({
            try {
                process.errorStream.use { err ->
                    val chunk = ByteArray(1024)
                    while (true) {
                        val n = err.read(chunk)
                        if (n == -1) break
                        buffer.append(chunk, n)
                    }
                }
            } catch (_: Exception) {}
        }, "root-queue-stderr").apply {
            isDaemon = true
            start()
        }
        return buffer
    }
}
