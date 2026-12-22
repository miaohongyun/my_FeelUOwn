package org.feeluown.mobile

import android.database.sqlite.SQLiteDatabase

/**
 * 本地音乐库 SQLite 迁移的最小端口。
 *
 * 只使用标准 SQLite DDL，生产环境由 Android SQLiteDatabase 适配，
 * JVM 单元测试由 sqlite-jdbc 适配，保证两处执行同一套迁移计划。
 */
interface LocalMusicMigrationPort {
    fun hasTable(name: String): Boolean
    fun columnNames(table: String): Set<String>
    fun execSql(sql: String)
}

/** 迁移列定义：createDefinition 用于建表，addType 用于 ALTER TABLE ADD COLUMN。 */
internal data class LocalMusicColumn(
    val name: String,
    val addType: String,
)

internal data class LocalMusicTableSchema(
    val name: String,
    val createSql: String,
    val addColumns: List<LocalMusicColumn>,
    val indexes: List<String>,
)

internal data class LocalMusicSchema(
    val tables: List<LocalMusicTableSchema>,
)

internal data class LocalMusicMigrationResult(
    val createdTables: Int = 0,
    val alteredColumns: Int = 0,
)

/**
 * 幂等、保留数据的表结构对齐：表不存在则建表，存在则逐列补齐缺失字段，
 * 索引一律 CREATE INDEX IF NOT EXISTS。任何步骤失败都向外抛出异常，
 * 由调用方所在事务回滚，绝不 DROP 既有表或清空用户数据。
 */
internal object LocalMusicMigration {
    fun ensureSchema(port: LocalMusicMigrationPort, schema: LocalMusicSchema): LocalMusicMigrationResult {
        var createdTables = 0
        var alteredColumns = 0
        schema.tables.forEach { table ->
            if (!port.hasTable(table.name)) {
                port.execSql(table.createSql)
                createdTables++
            } else {
                val existing = port.columnNames(table.name)
                table.addColumns.forEach { column ->
                    if (column.name !in existing) {
                        port.execSql("ALTER TABLE ${table.name} ADD COLUMN ${column.name} ${column.addType}")
                        alteredColumns++
                    }
                }
            }
            table.indexes.forEach(port::execSql)
        }
        return LocalMusicMigrationResult(createdTables, alteredColumns)
    }
}

/** 索引库 local_music_index_v3.db 的生产表结构，onCreate 与 onUpgrade 共用。 */
internal val IndexedLocalMusicSchema: LocalMusicSchema = LocalMusicSchema(
    tables = listOf(
        LocalMusicTableSchema(
            name = "tracks",
            createSql = """
            CREATE TABLE IF NOT EXISTS tracks (
                row_id TEXT PRIMARY KEY NOT NULL,
                id TEXT NOT NULL,
                local_uri TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                artists TEXT NOT NULL,
                album TEXT NOT NULL,
                source TEXT NOT NULL,
                source_type TEXT NOT NULL,
                provider_id TEXT,
                provider_name TEXT,
                cover_url TEXT,
                duration_ms INTEGER NOT NULL,
                lyrics TEXT,
                directory_id TEXT NOT NULL,
                directory_name TEXT NOT NULL,
                media_id INTEGER NOT NULL UNIQUE,
                date_added INTEGER NOT NULL,
                date_modified INTEGER NOT NULL,
                asset_id TEXT,
                quality_json TEXT,
                sha256 TEXT,
                file_size_bytes INTEGER
            )
            """.trimIndent(),
            addColumns = listOf(
                LocalMusicColumn("provider_id", "TEXT"),
                LocalMusicColumn("provider_name", "TEXT"),
                LocalMusicColumn("cover_url", "TEXT"),
                LocalMusicColumn("lyrics", "TEXT"),
                LocalMusicColumn("asset_id", "TEXT"),
                LocalMusicColumn("quality_json", "TEXT"),
                LocalMusicColumn("sha256", "TEXT"),
                LocalMusicColumn("file_size_bytes", "INTEGER"),
            ),
            indexes = listOf(
                "CREATE INDEX IF NOT EXISTS tracks_directory_idx ON tracks(directory_id)",
                "CREATE INDEX IF NOT EXISTS tracks_title_idx ON tracks(title)",
            ),
        ),
        LocalMusicTableSchema(
            name = "directories",
            createSql = "CREATE TABLE IF NOT EXISTS directories (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, cover_url TEXT)",
            addColumns = listOf(LocalMusicColumn("cover_url", "TEXT")),
            indexes = emptyList(),
        ),
        LocalMusicTableSchema(
            name = "meta",
            createSql = "CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)",
            addColumns = emptyList(),
            indexes = emptyList(),
        ),
    ),
)

/** 兼容媒体观察与元数据写入的旧库 local_music.db 生产表结构。 */
internal val LegacyLocalMusicSchema: LocalMusicSchema = LocalMusicSchema(
    tables = listOf(
        LocalMusicTableSchema(
            name = "tracks",
            createSql = """
            CREATE TABLE IF NOT EXISTS tracks (
                id TEXT PRIMARY KEY NOT NULL,
                local_uri TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                artists TEXT NOT NULL,
                album TEXT NOT NULL,
                source TEXT NOT NULL,
                source_type TEXT NOT NULL,
                cover_url TEXT,
                duration_ms INTEGER,
                lyrics TEXT,
                directory_id TEXT NOT NULL,
                directory_name TEXT NOT NULL,
                directory_cover_url TEXT,
                display_name TEXT NOT NULL,
                media_id INTEGER NOT NULL,
                date_added INTEGER NOT NULL,
                date_modified INTEGER NOT NULL,
                quality_json TEXT,
                sha256 TEXT,
                file_size_bytes INTEGER
            )
            """.trimIndent(),
            addColumns = listOf(
                LocalMusicColumn("cover_url", "TEXT"),
                LocalMusicColumn("duration_ms", "INTEGER"),
                LocalMusicColumn("lyrics", "TEXT"),
                LocalMusicColumn("directory_cover_url", "TEXT"),
                LocalMusicColumn("quality_json", "TEXT"),
                LocalMusicColumn("sha256", "TEXT"),
                LocalMusicColumn("file_size_bytes", "INTEGER"),
            ),
            indexes = listOf(
                "CREATE INDEX IF NOT EXISTS tracks_directory_idx ON tracks(directory_id)",
                "CREATE INDEX IF NOT EXISTS tracks_title_idx ON tracks(title)",
            ),
        ),
        LocalMusicTableSchema(
            name = "meta",
            createSql = "CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)",
            addColumns = emptyList(),
            indexes = emptyList(),
        ),
    ),
)

/** 将 Android SQLiteDatabase 适配为迁移端口。 */
internal fun SQLiteDatabase.asLocalMusicMigrationPort(): LocalMusicMigrationPort =
    object : LocalMusicMigrationPort {
        override fun hasTable(name: String): Boolean {
            rawQuery(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(name),
            ).use { cursor -> return cursor.moveToFirst() }
        }

        override fun columnNames(table: String): Set<String> {
            val names = linkedSetOf<String>()
            rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIndex >= 0) cursor.getString(nameIndex)?.let(names::add)
                }
            }
            return names
        }

        override fun execSql(sql: String) = execSQL(sql)
    }
