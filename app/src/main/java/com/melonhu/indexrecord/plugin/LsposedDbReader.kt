package com.melonhu.indexrecord.plugin

import android.content.Context
import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.melonhu.indexrecord.sync.TarStreamReader
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads LSPosed's `/data/adb/lspd/config/modules_config.db` (plus `-wal` when present)
 * via Root into a private temporary directory and parses it with the bundled SQLite driver.
 * Avoids relying on system `sqlite3` or the unstable `lspctl` CLI.
 */
object LsposedDbReader {
    private const val TAG = "LsposedDbReader"
    private const val CONFIG_DIR = "/data/adb/lspd/config"
    private const val DB_FILE = "modules_config.db"
    private const val WAL_FILE = "modules_config.db-wal"
    private const val TIMEOUT_MS = 8_000L
    private const val MAX_ENTRY_BYTES = 16 * 1024 * 1024
    private const val MAX_LINE_BYTES = 8 * 1024

    private val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "lspd-db-watchdog").apply { isDaemon = true }
    }

    data class ModuleState(
        val enabled: Boolean,
        val scopes: Set<String>
    )

    data class Snapshot(
        val frameworkName: String,
        val frameworkVersion: String?,
        val modules: Map<String, ModuleState>
    )

    fun readViaRoot(
        context: Context,
        userId: Int = context.applicationInfo.uid / 100_000
    ): Snapshot? {
        val tempDir = File(context.cacheDir, "lspd_db_${UUID.randomUUID()}")
        val script = """
            CFG='$CONFIG_DIR'
            [ -f "${'$'}CFG/$DB_FILE" ] && [ ! -L "${'$'}CFG/$DB_FILE" ] || exit 1
            PROP=""
            for p in /data/adb/modules/zygisk_lsposed/module.prop /data/adb/modules/riru_lsposed/module.prop /data/adb/modules/zygisk_vector/module.prop; do
              if [ -f "${'$'}p" ] && [ ! -L "${'$'}p" ]; then PROP="${'$'}p"; break; fi
            done
            if [ -n "${'$'}PROP" ]; then
              echo IR_PROP_BEGIN
              cat "${'$'}PROP" 2>/dev/null || true
              echo IR_PROP_END
            fi
            FILES="$DB_FILE"
            if [ -f "${'$'}CFG/$WAL_FILE" ] && [ ! -L "${'$'}CFG/$WAL_FILE" ]; then
              FILES="${'$'}FILES $WAL_FILE"
            fi
            echo IR_TAR_BEGIN
            tar -cf - -C "${'$'}CFG" ${'$'}FILES 2>/dev/null
        """.trimIndent()

        val process = try {
            ProcessBuilder("su", "-M", "-c", script).start()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start su to read LSPosed DB", e)
            return null
        }

        val timedOut = AtomicBoolean(false)
        val timer = watchdog.schedule({
            timedOut.set(true)
            process.destroyForcibly()
        }, TIMEOUT_MS, TimeUnit.MILLISECONDS)

        try {
            val input = BufferedInputStream(process.inputStream, 64 * 1024)
            var marker = readAsciiLine(input) ?: return null
            var frameworkName = "LSPosed"
            var frameworkVersion: String? = null
            if (marker == "IR_PROP_BEGIN") {
                val propLines = ArrayList<String>()
                while (true) {
                    val line = readAsciiLine(input) ?: return null
                    if (line == "IR_PROP_END") break
                    propLines.add(line)
                }
                val (parsedName, parsedVersion) = parseModuleProp(propLines.joinToString("\n"))
                frameworkName = parsedName
                frameworkVersion = parsedVersion
                marker = readAsciiLine(input) ?: return null
            }
            if (marker != "IR_TAR_BEGIN") return null

            if (!tempDir.mkdirs()) return null
            val tarReader = TarStreamReader(input, maxEntryBytes = MAX_ENTRY_BYTES)
            var sawDb = false
            while (true) {
                val entry = tarReader.nextEntry() ?: break
                val fileName = entry.name.removePrefix("./")
                if (fileName == DB_FILE || fileName == WAL_FILE) {
                    File(tempDir, fileName).writeBytes(entry.bytes)
                    if (fileName == DB_FILE) sawDb = true
                }
            }
            process.waitFor(2, TimeUnit.SECONDS)
            if (timedOut.get() || !sawDb) return null

            return parseDatabase(
                dbFile = File(tempDir, DB_FILE),
                userId = userId,
                frameworkName = frameworkName,
                frameworkVersion = frameworkVersion
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read LSPosed modules_config.db via Root", e)
            return null
        } finally {
            timer.cancel(false)
            process.destroyForcibly()
            tempDir.deleteRecursively()
        }
    }

    internal fun parseModuleProp(text: String): Pair<String, String?> {
        var name: String? = null
        var version: String? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("name=")) {
                name = line.removePrefix("name=").trim().takeIf { it.isNotEmpty() }
            } else if (line.startsWith("version=")) {
                version = line.removePrefix("version=").trim().takeIf { it.isNotEmpty() }
            }
        }
        return (name ?: "LSPosed") to version
    }

    internal fun parseDatabase(
        dbFile: File,
        userId: Int,
        frameworkName: String = "LSPosed",
        frameworkVersion: String? = null,
        driver: SQLiteDriver = BundledSQLiteDriver()
    ): Snapshot? {
        if (!dbFile.isFile) return null
        val connection = driver.open(dbFile.absolutePath)
        return try {
            val tables = readTableNames(connection)
            if ("scope" !in tables) return null

            val enabledMap = HashMap<String, Boolean>()
            val scopesMap = HashMap<String, MutableSet<String>>()

            if ("modules_state" in tables) {
                // Modern LSPosed / LSPosed Next / Vector schema
                queryPairs(
                    connection = connection,
                    sql = "SELECT module_pkg_name, enabled FROM modules_state WHERE user_id = ?",
                    intArg = userId
                ) { pkg, stmt ->
                    enabledMap[pkg] = stmt.getLong(1) != 0L
                }
                queryPairs(
                    connection = connection,
                    sql = "SELECT module_pkg_name, app_pkg_name FROM scope WHERE user_id = ?",
                    intArg = userId
                ) { pkg, stmt ->
                    val app = stmt.getText(1)
                    if (app.isNotBlank()) scopesMap.getOrPut(pkg) { LinkedHashSet() }.add(app)
                }
            } else if ("modules" in tables) {
                // Classic LSPosed 1.x schema
                val moduleCols = readColumnNames(connection, "modules")
                val scopeCols = readColumnNames(connection, "scope")
                if ("enabled" !in moduleCols || "mid" !in moduleCols || "mid" !in scopeCols) return null
                connection.prepare("SELECT module_pkg_name, enabled FROM modules").use { stmt ->
                    while (stmt.step()) {
                        val pkg = stmt.getText(0)
                        if (pkg.isNotBlank()) enabledMap[pkg] = stmt.getLong(1) != 0L
                    }
                }
                queryPairs(
                    connection = connection,
                    sql = "SELECT m.module_pkg_name, s.app_pkg_name FROM scope s JOIN modules m ON s.mid = m.mid WHERE s.user_id = ?",
                    intArg = userId
                ) { pkg, stmt ->
                    val app = stmt.getText(1)
                    if (app.isNotBlank()) scopesMap.getOrPut(pkg) { LinkedHashSet() }.add(app)
                }
            } else {
                return null
            }

            val allPkgs = enabledMap.keys + scopesMap.keys
            val modules = allPkgs.associateWith { pkg ->
                ModuleState(
                    enabled = enabledMap[pkg] == true,
                    scopes = scopesMap[pkg]?.toSet().orEmpty()
                )
            }
            Snapshot(
                frameworkName = frameworkName,
                frameworkVersion = frameworkVersion,
                modules = modules
            )
        } finally {
            connection.close()
        }
    }

    private fun readTableNames(connection: SQLiteConnection): Set<String> {
        val tables = HashSet<String>()
        connection.prepare(
            "SELECT name FROM sqlite_master WHERE type='table' AND name IN ('modules', 'modules_state', 'scope')"
        ).use { stmt ->
            while (stmt.step()) {
                tables.add(stmt.getText(0))
            }
        }
        return tables
    }

    private fun readColumnNames(connection: SQLiteConnection, table: String): Set<String> {
        val cols = HashSet<String>()
        connection.prepare("PRAGMA table_info($table)").use { stmt ->
            while (stmt.step()) {
                cols.add(stmt.getText(1))
            }
        }
        return cols
    }

    private inline fun queryPairs(
        connection: SQLiteConnection,
        sql: String,
        intArg: Int,
        onRow: (String, androidx.sqlite.SQLiteStatement) -> Unit
    ) {
        connection.prepare(sql).use { stmt ->
            stmt.bindLong(1, intArg.toLong())
            while (stmt.step()) {
                val key = stmt.getText(0)
                if (key.isNotBlank()) onRow(key, stmt)
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            if (b == '\n'.code) return out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            out.write(b)
            if (out.size() > MAX_LINE_BYTES) return null
        }
    }
}
