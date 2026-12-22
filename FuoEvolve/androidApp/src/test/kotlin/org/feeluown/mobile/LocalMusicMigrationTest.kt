package org.feeluown.mobile

import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.16-B1：用真实 SQLite（sqlite-jdbc）验证旧版本库升级的安全性与幂等性。
 * 夹具覆盖 v1 / v2 / v3 三个结构版本，并验证失败回滚时旧数据完整保留。
 */
class LocalMusicMigrationTest {
    private class JdbcPort(private val connection: Connection) : LocalMusicMigrationPort {
        override fun hasTable(name: String): Boolean = connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = '$name'",
            ).use { it.next() }
        }

        override fun columnNames(table: String): Set<String> = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rs ->
                val names = linkedSetOf<String>()
                while (rs.next()) names += rs.getString("name")
                names
            }
        }

        override fun execSql(sql: String) {
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun withDatabase(block: (Connection, JdbcPort) -> Unit) {
        val file = Files.createTempFile("k616-migration-", ".db").toFile()
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
                block(conn, JdbcPort(conn))
            }
        } finally {
            file.delete()
        }
    }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.columnSet(table: String): Set<String> = createStatement().use { statement ->
        statement.executeQuery("PRAGMA table_info($table)").use { rs ->
            val names = linkedSetOf<String>()
            while (rs.next()) names += rs.getString("name")
            names
        }
    }

    private fun Connection.rowCount(table: String): Int = createStatement().use { statement ->
        statement.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getInt(1) }
    }

    private fun Connection.firstString(table: String, column: String): String? = createStatement().use { statement ->
        statement.executeQuery("SELECT $column FROM $table LIMIT 1").use {
            if (it.next()) it.getString(1) else null
        }
    }

    /** 旧索引库 v1：基础列齐全，缺少 asset_id/quality_json/sha256/file_size_bytes 与 directories 表。 */
    private fun Connection.createIndexedV1() {
        exec(
            """
            CREATE TABLE tracks (
                row_id TEXT PRIMARY KEY NOT NULL, id TEXT NOT NULL, local_uri TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL, artists TEXT NOT NULL, album TEXT NOT NULL, source TEXT NOT NULL,
                source_type TEXT NOT NULL, provider_id TEXT, provider_name TEXT, cover_url TEXT,
                duration_ms INTEGER NOT NULL, lyrics TEXT, directory_id TEXT NOT NULL,
                directory_name TEXT NOT NULL, media_id INTEGER NOT NULL UNIQUE,
                date_added INTEGER NOT NULL, date_modified INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        exec("CREATE TABLE meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        exec(
            """
            INSERT INTO tracks (row_id, id, local_uri, title, artists, album, source, source_type,
                duration_ms, directory_id, directory_name, media_id, date_added, date_modified)
            VALUES ('content://media/1', 'local:content://media/1', 'content://media/1', '晴天', '周杰伦',
                '叶惠美', 'local', 'LocalMediaStore', 269000, 'Music/', '歌曲', 1, 100, 200)
            """.trimIndent(),
        )
        exec("INSERT INTO meta (key, value) VALUES ('initialized', '1')")
    }

    /** 旧索引库 v2：已有 asset_id 与 quality_json，缺少 sha256 / file_size_bytes。 */
    private fun Connection.createIndexedV2() {
        createIndexedV1()
        exec("ALTER TABLE tracks ADD COLUMN asset_id TEXT")
        exec("ALTER TABLE tracks ADD COLUMN quality_json TEXT")
        exec("CREATE TABLE directories (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, cover_url TEXT)")
        exec("INSERT INTO directories (id, name, cover_url) VALUES ('Music/', '歌曲', NULL)")
    }

    /** 旧兼容库 v1：基础列，缺少 quality_json / sha256 / file_size_bytes / directory_cover_url。 */
    private fun Connection.createLegacyV1() {
        exec(
            """
            CREATE TABLE tracks (
                id TEXT PRIMARY KEY NOT NULL, local_uri TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL, artists TEXT NOT NULL, album TEXT NOT NULL,
                source TEXT NOT NULL, source_type TEXT NOT NULL, cover_url TEXT,
                duration_ms INTEGER, lyrics TEXT, directory_id TEXT NOT NULL,
                directory_name TEXT NOT NULL, display_name TEXT NOT NULL,
                media_id INTEGER NOT NULL, date_added INTEGER NOT NULL, date_modified INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        exec("CREATE TABLE meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        exec(
            """
            INSERT INTO tracks (id, local_uri, title, artists, album, source, source_type,
                directory_id, directory_name, display_name, media_id, date_added, date_modified)
            VALUES ('local:content://media/9', 'content://media/9', '稻香', '周杰伦', '魔杰座',
                'local', 'LocalMediaStore', 'Music/', '歌曲', '稻香.mp3', 9, 300, 400)
            """.trimIndent(),
        )
    }

    /** 旧兼容库 v2：已有 quality_json 与 sha256，缺少 file_size_bytes / directory_cover_url。 */
    private fun Connection.createLegacyV2() {
        createLegacyV1()
        exec("ALTER TABLE tracks ADD COLUMN quality_json TEXT")
        exec("ALTER TABLE tracks ADD COLUMN sha256 TEXT")
    }

    private fun assertIndexedSchemaColumns(conn: Connection) {
        val columns = conn.columnSet("tracks")
        IndexedLocalMusicSchema.tables.first { it.name == "tracks" }.addColumns.forEach { column ->
            assertTrue(column.name in columns, "missing column ${column.name}")
        }
        assertTrue(conn.hasTable("directories"))
        assertTrue(conn.hasTable("meta"))
    }

    private fun Connection.hasTable(name: String): Boolean = createStatement().use { statement ->
        statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='$name'").use { it.next() }
    }

    @Test
    fun indexedV1UpgradePreservesRowsAndAddsColumns() = withDatabase { conn, port ->
        conn.createIndexedV1()
        val result = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertEquals(1, conn.rowCount("tracks"))
        assertEquals("晴天", conn.firstString("tracks", "title"))
        assertEquals("1", conn.firstString("meta", "value"))
        assertTrue(result.alteredColumns >= 4)
        assertIndexedSchemaColumns(conn)
    }

    @Test
    fun indexedV2UpgradePreservesRowsAndDirectories() = withDatabase { conn, port ->
        conn.createIndexedV2()
        LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertEquals(1, conn.rowCount("tracks"))
        assertEquals(1, conn.rowCount("directories"))
        assertEquals("晴天", conn.firstString("tracks", "title"))
        assertIndexedSchemaColumns(conn)
    }

    @Test
    fun indexedUpgradeIsIdempotent() = withDatabase { conn, port ->
        conn.createIndexedV2()
        val first = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        val second = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        val third = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertTrue(first.alteredColumns > 0)
        assertEquals(0, second.alteredColumns)
        assertEquals(0, third.alteredColumns)
        assertEquals(0, second.createdTables)
        assertEquals(1, conn.rowCount("tracks"))
        assertEquals("晴天", conn.firstString("tracks", "title"))
    }

    @Test
    fun emptyDatabaseCreatesAllTablesAndIndexes() = withDatabase { conn, port ->
        val result = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertEquals(3, result.createdTables)
        assertEquals(0, result.alteredColumns)
        assertTrue(conn.hasTable("tracks"))
        assertTrue(conn.hasTable("directories"))
        assertTrue(conn.hasTable("meta"))
        val indexes = conn.createStatement().use { s ->
            s.executeQuery("SELECT name FROM sqlite_master WHERE type='index'").use { rs ->
                val set = mutableSetOf<String>()
                while (rs.next()) set += rs.getString(1)
                set
            }
        }
        assertTrue("tracks_directory_idx" in indexes)
        assertTrue("tracks_title_idx" in indexes)
    }

    @Test
    fun legacyV1UpgradePreservesRowsAndAddsAllColumns() = withDatabase { conn, port ->
        conn.createLegacyV1()
        val result = LocalMusicMigration.ensureSchema(port, LegacyLocalMusicSchema)
        assertEquals(1, conn.rowCount("tracks"))
        assertEquals("稻香", conn.firstString("tracks", "title"))
        assertTrue(result.alteredColumns >= 4)
        LegacyLocalMusicSchema.tables.first { it.name == "tracks" }.addColumns.forEach { column ->
            assertTrue(column.name in conn.columnSet("tracks"), "missing ${column.name}")
        }
    }

    @Test
    fun legacyV2UpgradePreservesRowsAndIsIdempotent() = withDatabase { conn, port ->
        conn.createLegacyV2()
        val first = LocalMusicMigration.ensureSchema(port, LegacyLocalMusicSchema)
        val second = LocalMusicMigration.ensureSchema(port, LegacyLocalMusicSchema)
        assertEquals(1, conn.rowCount("tracks"))
        assertEquals("周杰伦", conn.firstString("tracks", "artists"))
        assertTrue(first.alteredColumns >= 1)
        assertEquals(0, second.alteredColumns)
    }

    @Test
    fun upgradedOldRowsDoNotClaimVerifiedSha256() = withDatabase { conn, port ->
        conn.createIndexedV1()
        LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        val sha = conn.createStatement().use { s ->
            s.executeQuery("SELECT sha256 FROM tracks LIMIT 1").use { if (it.next()) it.getString(1) else "unexpected" }
        }
        assertEquals(null, sha)
    }

    @Test
    fun partialMigrationFailureRollsBackAndKeepsOriginalRows() = withDatabase { conn, port ->
        conn.createIndexedV1()
        conn.autoCommit = false
        var calls = 0
        val failingPort = object : LocalMusicMigrationPort by port {
            override fun execSql(sql: String) {
                calls++
                if (calls == 4) throw IllegalStateException("simulated storage failure")
                port.execSql(sql)
            }
        }
        assertFailsWith<IllegalStateException> {
            LocalMusicMigration.ensureSchema(failingPort, IndexedLocalMusicSchema)
        }
        conn.rollback()
        conn.autoCommit = true
        assertEquals(1, conn.rowCount("tracks"))
        assertEquals("晴天", conn.firstString("tracks", "title"))
        assertFalse(conn.columnSet("tracks").contains("file_size_bytes"))
    }

    @Test
    fun repeatedFailureStillAllowsLaterSuccessfulMigration() = withDatabase { conn, port ->
        conn.createIndexedV1()
        conn.autoCommit = false
        assertFailsWith<IllegalStateException> {
            LocalMusicMigration.ensureSchema(object : LocalMusicMigrationPort by port {
                override fun execSql(sql: String) = throw IllegalStateException("first failure")
            }, IndexedLocalMusicSchema)
        }
        conn.rollback()
        conn.autoCommit = true
        assertEquals("晴天", conn.firstString("tracks", "title"))
        val result = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertTrue(result.alteredColumns > 0)
        assertIndexedSchemaColumns(conn)
    }

    @Test
    fun legacyMigrationPreservesLyricsAndMetadata() = withDatabase { conn, port ->
        conn.createLegacyV2()
        conn.exec("UPDATE tracks SET lyrics = '窗外的麻雀', sha256 = 'abc123' WHERE media_id = 9")
        LocalMusicMigration.ensureSchema(port, LegacyLocalMusicSchema)
        assertEquals("窗外的麻雀", conn.firstString("tracks", "lyrics"))
        assertEquals("abc123", conn.firstString("tracks", "sha256"))
    }

    @Test
    fun alignedSchemaMigrationIsNoOp() = withDatabase { conn, port ->
        conn.createIndexedV2()
        val first = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        val columnsBefore = conn.columnSet("tracks")
        val second = LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertEquals(0, second.alteredColumns)
        assertEquals(0, second.createdTables)
        assertEquals(columnsBefore, conn.columnSet("tracks"))
        assertTrue(first.alteredColumns > 0)
    }

    @Test
    fun allThreeIndexedStructuralVersionsPreserveData() = withDatabase { conn, port ->
        conn.createIndexedV1()
        assertEquals(1, conn.rowCount("tracks"))
        conn.exec("ALTER TABLE tracks ADD COLUMN asset_id TEXT")
        assertEquals(1, conn.rowCount("tracks"))
        conn.exec("ALTER TABLE tracks ADD COLUMN quality_json TEXT")
        assertEquals(1, conn.rowCount("tracks"))
        LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertEquals(1, conn.rowCount("tracks"))
        assertEquals("晴天", conn.firstString("tracks", "title"))
    }

    @Test
    fun directoryAndMetaTablesNeverDropped() = withDatabase { conn, port ->
        conn.createIndexedV2()
        conn.exec("INSERT INTO meta (key, value) VALUES ('media_fingerprint', 'keep-me')")
        LocalMusicMigration.ensureSchema(port, IndexedLocalMusicSchema)
        assertEquals("keep-me", conn.createStatement().use { s ->
            s.executeQuery("SELECT value FROM meta WHERE key='media_fingerprint'").use {
                if (it.next()) it.getString(1) else null
            }
        })
        assertEquals(1, conn.rowCount("directories"))
    }

    @Test
    fun legacyEmptyDatabaseCreatesFullSchema() = withDatabase { conn, port ->
        val result = LocalMusicMigration.ensureSchema(port, LegacyLocalMusicSchema)
        assertEquals(2, result.createdTables)
        assertTrue(conn.hasTable("meta"))
    }
}
