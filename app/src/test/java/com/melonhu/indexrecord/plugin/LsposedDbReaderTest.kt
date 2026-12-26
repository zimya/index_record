package com.melonhu.indexrecord.plugin

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LsposedDbReaderTest {
    private fun SQLiteConnection.exec(sql: String) {
        prepare(sql).use { it.step() }
    }

    @Test
    fun parsesModernSchemaAndFiltersByUserId() {
        val dir = Files.createTempDirectory("lspd_modern_").toFile()
        try {
            val dbFile = File(dir, "modules_config.db")
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.exec("CREATE TABLE modules (module_pkg_name text PRIMARY KEY NOT NULL, apk_path text);")
                conn.exec(
                    """
                    CREATE TABLE modules_state(
                        module_pkg_name text NOT NULL,
                        user_id integer NOT NULL,
                        enabled BOOLEAN DEFAULT 0,
                        scope_request_blocked BOOLEAN DEFAULT 0,
                        PRIMARY KEY (module_pkg_name, user_id)
                    );
                    """.trimIndent()
                )
                conn.exec(
                    """
                    CREATE TABLE scope (
                        module_pkg_name text NOT NULL,
                        app_pkg_name text NOT NULL,
                        user_id integer NOT NULL,
                        PRIMARY KEY (module_pkg_name, app_pkg_name, user_id)
                    );
                    """.trimIndent()
                )
                conn.exec("INSERT INTO modules VALUES ('com.melonhu.indexrecord.plugin.bluesky', '/data/app/bsky.apk');")
                conn.exec("INSERT INTO modules_state VALUES ('com.melonhu.indexrecord.plugin.bluesky', 0, 1, 0);")
                conn.exec("INSERT INTO modules_state VALUES ('com.melonhu.indexrecord.plugin.zhihu', 0, 0, 0);")
                conn.exec("INSERT INTO modules_state VALUES ('com.melonhu.indexrecord.plugin.zhihu', 999, 1, 0);")
                conn.exec("INSERT INTO scope VALUES ('com.melonhu.indexrecord.plugin.bluesky', 'xyz.blueskyweb.app', 0);")
                conn.exec("INSERT INTO scope VALUES ('com.melonhu.indexrecord.plugin.zhihu', 'com.zhihu.android', 999);")
            }

            val snap = LsposedDbReader.parseDatabase(
                dbFile = dbFile,
                userId = 0,
                frameworkName = "LSPosed",
                frameworkVersion = "v2.2.1 (7912)"
            )
            assertNotNull(snap)
            assertEquals("LSPosed", snap!!.frameworkName)
            assertEquals("v2.2.1 (7912)", snap.frameworkVersion)
            assertEquals(
                LsposedDbReader.ModuleState(enabled = true, scopes = setOf("xyz.blueskyweb.app")),
                snap.modules["com.melonhu.indexrecord.plugin.bluesky"]
            )
            assertEquals(
                LsposedDbReader.ModuleState(enabled = false, scopes = emptySet()),
                snap.modules["com.melonhu.indexrecord.plugin.zhihu"]
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parsesClassicSchema() {
        val dir = Files.createTempDirectory("lspd_classic_").toFile()
        try {
            val dbFile = File(dir, "modules_config.db")
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.exec("CREATE TABLE modules (mid integer PRIMARY KEY, module_pkg_name text, apk_path text, enabled boolean);")
                conn.exec("CREATE TABLE scope (mid integer, app_pkg_name text, user_id integer);")
                conn.exec("INSERT INTO modules VALUES (1, 'com.melonhu.indexrecord.plugin.bluesky', '/data/app/bsky.apk', 1);")
                conn.exec("INSERT INTO modules VALUES (2, 'com.melonhu.indexrecord.plugin.zhihu', '/data/app/zh.apk', 0);")
                conn.exec("INSERT INTO scope VALUES (1, 'xyz.blueskyweb.app', 0);")
                conn.exec("INSERT INTO scope VALUES (2, 'com.zhihu.android', 0);")
                conn.exec("INSERT INTO scope VALUES (1, 'other.user.app', 10);")
            }

            val snap = LsposedDbReader.parseDatabase(dbFile = dbFile, userId = 0)
            assertNotNull(snap)
            assertEquals(
                LsposedDbReader.ModuleState(enabled = true, scopes = setOf("xyz.blueskyweb.app")),
                snap!!.modules["com.melonhu.indexrecord.plugin.bluesky"]
            )
            assertEquals(
                LsposedDbReader.ModuleState(enabled = false, scopes = setOf("com.zhihu.android")),
                snap.modules["com.melonhu.indexrecord.plugin.zhihu"]
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parsesCopiedWalDatabaseWithoutShm() {
        val srcDir = Files.createTempDirectory("lspd_wal_src_").toFile()
        val copyDir = Files.createTempDirectory("lspd_wal_copy_").toFile()
        try {
            val srcDb = File(srcDir, "modules_config.db")
            val conn = BundledSQLiteDriver().open(srcDb.absolutePath)
            try {
                conn.exec("PRAGMA journal_mode=WAL;")
                conn.exec("CREATE TABLE modules_state(module_pkg_name text NOT NULL, user_id integer NOT NULL, enabled BOOLEAN DEFAULT 0);")
                conn.exec("CREATE TABLE scope(module_pkg_name text NOT NULL, app_pkg_name text NOT NULL, user_id integer NOT NULL);")
                conn.exec("INSERT INTO modules_state VALUES ('com.melonhu.indexrecord.plugin.bluesky', 0, 1);")
                conn.exec("INSERT INTO scope VALUES ('com.melonhu.indexrecord.plugin.bluesky', 'xyz.blueskyweb.app', 0);")
                // Copy db + wal (intentionally omitting -shm) while WAL is still open.
                File(srcDir, "modules_config.db").copyTo(File(copyDir, "modules_config.db"), overwrite = true)
                val wal = File(srcDir, "modules_config.db-wal")
                assertTrue("Expected WAL file to exist", wal.isFile)
                wal.copyTo(File(copyDir, "modules_config.db-wal"), overwrite = true)
            } finally {
                conn.close()
            }

            val snap = LsposedDbReader.parseDatabase(File(copyDir, "modules_config.db"), userId = 0)
            assertNotNull(snap)
            assertEquals(
                LsposedDbReader.ModuleState(enabled = true, scopes = setOf("xyz.blueskyweb.app")),
                snap!!.modules["com.melonhu.indexrecord.plugin.bluesky"]
            )
        } finally {
            srcDir.deleteRecursively()
            copyDir.deleteRecursively()
        }
    }

    @Test
    fun parsesModuleProp() {
        val (name, version) = LsposedDbReader.parseModuleProp(
            """
            id=zygisk_lsposed
            name=LSPosed
            version=v2.2.1 (7912)
            versionCode=7912
            """.trimIndent()
        )
        assertEquals("LSPosed", name)
        assertEquals("v2.2.1 (7912)", version)

        val (defaultName, missingVersion) = LsposedDbReader.parseModuleProp("id=unknown")
        assertEquals("LSPosed", defaultName)
        assertNull(missingVersion)
    }
}
