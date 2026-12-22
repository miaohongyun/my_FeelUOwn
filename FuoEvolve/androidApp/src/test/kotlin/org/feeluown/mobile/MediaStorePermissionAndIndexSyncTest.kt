package org.feeluown.mobile

import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.17-A2：MediaStore 权限异常真实传播与数据库写入边界的生产调用链测试。
 *
 * 通过可注入的 [MediaStoreAudioQueryPort] + 真实 sqlite-jdbc 数据库驱动生产编排
 * [LocalMusicIndexSyncCoordinator]，无需 Android 真机即可证明：
 * - 查询阶段 / Cursor 遍历阶段 SecurityException 向上传播为 AccessDenied；
 * - 权限拒绝与查询返回 null 时既有索引、歌词、SHA-256、fingerprint、initialized 全部保留；
 * - 重新授权后正常重新扫描恢复；
 * - 正常空 Cursor 允许保存空索引；
 * - 扫描取消不写半成品；
 * - 图片封面查询失败不影响歌曲索引。
 */
class MediaStorePermissionAndIndexSyncTest {
    /** 真实 sqlite-jdbc 数据库适配生产 [IndexedLocalMusicStore]。 */
    private class JdbcStore(private val connection: Connection) : IndexedLocalMusicStore {
        override fun readIndexedTracks(settings: LocalMusicScanSettings): List<MusicTrack> {
            val result = mutableListOf<MusicTrack>()
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    """
                    SELECT id, title, artists, album, source, source_type, provider_id, provider_name,
                           cover_url, duration_ms, local_uri, lyrics, directory_id, quality_json, sha256, file_size_bytes
                    FROM tracks ORDER BY date_added DESC, title COLLATE NOCASE ASC
                    """.trimIndent(),
                ).use { rs ->
                    while (rs.next()) {
                        result += MusicTrack(
                            id = rs.getString(1).orEmpty(),
                            title = rs.getString(2).orEmpty(),
                            artists = rs.getString(3).orEmpty(),
                            album = rs.getString(4).orEmpty(),
                            source = rs.getString(5).orEmpty(),
                            sourceType = runCatching { TrackSourceType.valueOf(rs.getString(6).orEmpty()) }
                                .getOrDefault(TrackSourceType.LocalMediaStore),
                            providerId = rs.getString(7)?.takeIf { it.isNotBlank() },
                            providerName = rs.getString(8)?.takeIf { it.isNotBlank() },
                            coverUrl = rs.getString(9)?.takeIf { it.isNotBlank() },
                            durationMs = rs.getLong(10).takeIf { it > 0 },
                            localUri = rs.getString(11).orEmpty(),
                            lyrics = rs.getString(12)?.takeIf { it.isNotBlank() },
                            localDirectoryId = rs.getString(13).orEmpty(),
                            quality = LocalTrackMetadataCodec.decodeQuality(rs.getString(14)),
                            sha256 = rs.getString(15)?.takeIf { it.isNotBlank() },
                            fileSizeBytes = LocalTrackMetadataCodec.decodeFileSize(rs.getString(16)),
                        )
                    }
                }
            }
            return result
        }

        override fun readStoredSignatures(): Map<Long, StoredIndexedSignature> {
            val result = linkedMapOf<Long, StoredIndexedSignature>()
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT media_id, date_modified, local_uri, asset_id, sha256, lyrics FROM tracks")
                    .use { rs ->
                        while (rs.next()) {
                            result[rs.getLong(1)] = StoredIndexedSignature(
                                dateModified = rs.getLong(2),
                                localUri = rs.getString(3).orEmpty(),
                                assetId = rs.getString(4)?.takeIf { it.isNotBlank() },
                                sha256 = rs.getString(5)?.takeIf { it.isNotBlank() },
                                lyrics = rs.getString(6)?.takeIf { it.isNotBlank() },
                            )
                        }
                    }
            }
            return result
        }

        override fun indexMeta(key: String): String? = connection.prepareStatement("SELECT value FROM meta WHERE key = ?")
            .use { ps ->
                ps.setString(1, key)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }

        override fun putIndexMeta(key: String, value: String) {
            connection.prepareStatement("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)").use { ps ->
                ps.setString(1, key)
                ps.setString(2, value)
                ps.executeUpdate()
            }
        }

        override fun existingMediaIds(): List<Long> {
            val ids = mutableListOf<Long>()
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT media_id FROM tracks").use { rs ->
                    while (rs.next()) ids += rs.getLong(1)
                }
            }
            return ids
        }

        override fun deleteTrack(mediaId: Long) {
            connection.prepareStatement("DELETE FROM tracks WHERE media_id = ?").use { ps ->
                ps.setLong(1, mediaId)
                ps.executeUpdate()
            }
        }

        override fun replaceTrack(record: IndexedTrackRecord) {
            val columns = listOf(
                "row_id", "id", "local_uri", "title", "artists", "album", "source", "source_type",
                "provider_id", "provider_name", "cover_url", "duration_ms", "lyrics", "directory_id",
                "directory_name", "media_id", "date_added", "date_modified", "asset_id",
                "quality_json", "sha256", "file_size_bytes",
            )
            val values = record.toColumnValues()
            val placeholders = columns.joinToString(",") { "?" }
            connection.prepareStatement(
                "INSERT OR REPLACE INTO tracks(${columns.joinToString(",")}) VALUES($placeholders)",
            ).use { ps ->
                columns.forEachIndexed { index, column ->
                    when (val value = values[column]) {
                        null -> ps.setNull(index + 1, java.sql.Types.NULL)
                        is String -> ps.setString(index + 1, value)
                        is Long -> ps.setLong(index + 1, value)
                        is Int -> ps.setInt(index + 1, value)
                        else -> ps.setString(index + 1, value.toString())
                    }
                }
                ps.executeUpdate()
            }
        }

        override fun clearDirectories() {
            connection.createStatement().use { it.execute("DELETE FROM directories") }
        }

        override fun replaceDirectory(directory: LocalMusicDirectory) {
            connection.prepareStatement("INSERT OR REPLACE INTO directories(id, name, cover_url) VALUES(?,?,?)").use { ps ->
                ps.setString(1, directory.id)
                ps.setString(2, directory.name)
                ps.setString(3, directory.coverUrl)
                ps.executeUpdate()
            }
        }

        override fun inTransaction(block: () -> Unit) {
            connection.autoCommit = false
            try {
                block()
                connection.commit()
            } catch (t: Throwable) {
                connection.rollback()
                throw t
            } finally {
                connection.autoCommit = true
            }
        }
    }

    private fun queryPort(outcome: () -> MediaStoreAudioQueryOutcome): MediaStoreAudioQueryPort =
        object : MediaStoreAudioQueryPort {
            override fun queryAudioRows(): MediaStoreAudioQueryOutcome = outcome()
        }

    private fun audioRow(
        mediaId: Long,
        title: String = "晴天",
        artist: String = "周杰伦",
        dateModified: Long = 1000L,
    ): IndexedAudioRow = IndexedAudioRow(
        uri = "content://media/external/audio/media/$mediaId",
        title = title,
        artist = artist,
        album = "专辑",
        albumId = 10L,
        durationMs = 200_000L,
        displayName = "$title.mp3",
        relativePath = "Music/",
        filePath = "",
        directory = LocalMusicDirectory("Music/", "歌曲", 0),
        mediaId = mediaId,
        dateAdded = 1000L,
        dateModified = dateModified,
    )

    private fun withDatabase(block: (Connection, JdbcStore) -> Unit) {
        val file = Files.createTempFile("k617-permission-", ".db").toFile()
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
                LocalMusicMigration.ensureSchema(
                    object : LocalMusicMigrationPort {
                        override fun hasTable(name: String): Boolean = conn.createStatement().use { st ->
                            st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='$name'")
                                .use { it.next() }
                        }
                        override fun columnNames(table: String): Set<String> = conn.createStatement().use { st ->
                            st.executeQuery("PRAGMA table_info($table)").use { rs ->
                                val names = linkedSetOf<String>()
                                while (rs.next()) names += rs.getString("name")
                                names
                            }
                        }
                        override fun execSql(sql: String) {
                            conn.createStatement().use { it.execute(sql) }
                        }
                    },
                    IndexedLocalMusicSchema,
                )
                block(conn, JdbcStore(conn))
            }
        } finally {
            file.delete()
        }
    }

    private fun coordinator(
        query: MediaStoreAudioQueryPort,
        store: IndexedLocalMusicStore,
        active: () -> Boolean = { true },
        coverQuery: () -> Map<String, String> = { emptyMap() },
        lyricsQuery: () -> Map<String, String> = { emptyMap() },
        inspect: (IndexedAudioRow, MusicTrack, () -> Boolean) -> LocalAudioAsset? = { _, _, _ -> null },
        warnings: MutableList<String> = mutableListOf(),
    ): LocalMusicIndexSyncCoordinator = LocalMusicIndexSyncCoordinator(
        audioQuery = query,
        store = { store },
        scanSettings = { LocalMusicScanSettings() },
        coverQuery = coverQuery,
        lyricsQuery = lyricsQuery,
        appLyricsQuery = { emptyMap() },
        metadataOverridesQuery = { emptyMap() },
        metadataOverridesSink = { },
        assetsByUri = { emptyMap() },
        inspect = inspect,
        coverUriOf = { uri, _ -> "fuo-cover:?audio=$uri" },
        logWarning = { warnings += it },
    )

    /** 建立一份"已有用户歌曲索引"：含歌词、SHA-256、fingerprint、initialized。 */
    private fun seedExistingIndex(conn: Connection, store: JdbcStore) {
        val row = audioRow(42L, dateModified = 1000L)
        val track = row.toTrack(null, null, null, { uri, _ -> "fuo-cover:?audio=$uri" })
            .copy(sha256 = "abc123def456", fileSizeBytes = 123456L)
        store.inTransaction {
            store.replaceTrack(
                row.toRecord(
                    baseTrack = track,
                    directory = row.directory,
                    mediaId = row.mediaId,
                    dateAdded = row.dateAdded,
                    dateModified = row.dateModified,
                    assetId = null,
                ),
            )
            store.replaceDirectory(row.directory)
            store.putIndexMeta(INDEX_KEY_INITIALIZED, "1")
            store.putIndexMeta(INDEX_KEY_LAYOUT_VERSION, INDEX_LAYOUT_VERSION)
            store.putIndexMeta(INDEX_KEY_FINGERPRINT, mediaFingerprint(listOf(row)))
        }
        assertEquals(1, conn.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM tracks").use { rs -> rs.next(); rs.getInt(1) } })
    }

    private fun Connection.snapshot(): IndexSnapshot = IndexSnapshot(
        tracks = createStatement().use { it.executeQuery("SELECT media_id, title, lyrics, sha256, file_size_bytes FROM tracks").use { rs ->
            val list = mutableListOf<List<String?>>()
            while (rs.next()) list += listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5))
            list
        } },
        initialized = createStatement().use { it.executeQuery("SELECT value FROM meta WHERE key='initialized'").use { rs -> if (rs.next()) rs.getString(1) else null } },
        layout = createStatement().use { it.executeQuery("SELECT value FROM meta WHERE key='layout_version'").use { rs -> if (rs.next()) rs.getString(1) else null } },
        fingerprint = createStatement().use { it.executeQuery("SELECT value FROM meta WHERE key='media_fingerprint'").use { rs -> if (rs.next()) rs.getString(1) else null } },
    )

    private data class IndexSnapshot(
        val tracks: List<List<String?>>,
        val initialized: String?,
        val layout: String?,
        val fingerprint: String?,
    )

    @Test
    fun queryStageSecurityExceptionPropagatesAsAccessDeniedAndKeepsFullIndex() = withDatabase { conn, store ->
        seedExistingIndex(conn, store)
        val before = conn.snapshot()
        val warnings = mutableListOf<String>()
        // 生产端口（AndroidMediaStoreAudioQueryPort）经执行器把查询阶段 SecurityException 转为 AccessDenied。
        val deniedOutcome = MediaStoreAudioQueryExecutor<Unit>(
            executeQuery = { throw SecurityException("audio permission revoked") },
            parseRows = { emptyList() },
        ).run()
        val c = coordinator(queryPort({ deniedOutcome }), store, warnings = warnings)
        val result = c.refreshDatabase(isActive = { true })
        assertEquals(before, conn.snapshot())
        assertEquals(1, result.size)
        assertEquals("abc123def456", result.first().sha256)
        assertEquals(123456L, result.first().fileSizeBytes)
        assertTrue(warnings.any { "unavailable" in it })
        assertFalse(c.isDatabaseStale())
    }

    @Test
    fun queryExecutorDistinguishesAllFourMediaStoreOutcomes() {
        // 查询阶段 SecurityException → AccessDenied
        assertEquals(
            MediaStoreAudioQueryOutcome.AccessDenied,
            MediaStoreAudioQueryExecutor<Unit>(
                executeQuery = { throw SecurityException("query denied") },
                parseRows = { emptyList() },
            ).run(),
        )
        // Cursor 遍历阶段 SecurityException → AccessDenied
        assertEquals(
            MediaStoreAudioQueryOutcome.AccessDenied,
            MediaStoreAudioQueryExecutor(
                executeQuery = { "cursor" },
                parseRows = { throw SecurityException("iteration denied") },
            ).run(),
        )
        // 查询返回 null → QueryReturnedNull（不得当成空结果）
        assertEquals(
            MediaStoreAudioQueryOutcome.QueryReturnedNull,
            MediaStoreAudioQueryExecutor<String>(executeQuery = { null }, parseRows = { emptyList() }).run(),
        )
        // 正常空 Cursor → Rows(emptyList())（允许保存空索引）
        assertEquals(
            MediaStoreAudioQueryOutcome.Rows(emptyList()),
            MediaStoreAudioQueryExecutor(executeQuery = { "cursor" }, parseRows = { emptyList() }).run(),
        )
        // 正常有歌曲 → Rows(rows)
        val row = audioRow(1L)
        assertEquals(
            MediaStoreAudioQueryOutcome.Rows(listOf(row)),
            MediaStoreAudioQueryExecutor(executeQuery = { "cursor" }, parseRows = { listOf(row) }).run(),
        )
    }

    @Test
    fun cursorIterationSecurityExceptionPropagatesAsAccessDeniedAndKeepsIndex() = withDatabase { conn, store ->
        seedExistingIndex(conn, store)
        val before = conn.snapshot()
        // 通过真实执行器模拟 Cursor 遍历中抛 SecurityException，产出 AccessDenied 交给生产编排。
        val outcome = MediaStoreAudioQueryExecutor(
            executeQuery = { "cursor" },
            parseRows = { _: String -> throw SecurityException("permission revoked mid-cursor") },
        ).run()
        val c = coordinator(queryPort({ outcome }), store)
        c.refreshDatabase(isActive = { true })
        assertEquals(before, conn.snapshot())
    }

    @Test
    fun queryReturnedNullKeepsIndexInsteadOfClearing() = withDatabase { conn, store ->
        seedExistingIndex(conn, store)
        val before = conn.snapshot()
        val c = coordinator(queryPort({ MediaStoreAudioQueryOutcome.QueryReturnedNull }), store)
        val result = c.refreshDatabase(isActive = { true })
        assertEquals(before, conn.snapshot())
        assertEquals(1, result.size)
        assertFalse(c.isDatabaseStale())
    }

    @Test
    fun revokedThenReauthorizedRescansAndRestoresWithoutUserReimport() = withDatabase { conn, store ->
        seedExistingIndex(conn, store)
        var authorized = false
        val query = queryPort {
            if (!authorized) MediaStoreAudioQueryOutcome.AccessDenied
            else MediaStoreAudioQueryOutcome.Rows(listOf(audioRow(42L, dateModified = 1000L)))
        }
        val c = coordinator(query, store)
        // 撤销权限：索引不动。
        val before = conn.snapshot()
        c.refreshDatabase(isActive = { true })
        assertEquals(before, conn.snapshot())
        // 重新授权：正常重新扫描，索引仍在且可继续同步新增歌曲。
        authorized = true
        assertFalse(c.isDatabaseStale())
        c.refreshDatabase(isActive = { true })
        assertEquals(1, conn.snapshot().tracks.size)
        val restored = c.refreshDatabase(isActive = { true })
        assertEquals(1, restored.size)
        assertEquals("abc123def456", restored.first().sha256)
    }

    @Test
    fun normalEmptyCursorIsAllowedToSaveEmptyIndex() = withDatabase { conn, store ->
        seedExistingIndex(conn, store)
        val c = coordinator(queryPort({ MediaStoreAudioQueryOutcome.Rows(emptyList()) }), store)
        val result = c.refreshDatabase(isActive = { true })
        assertTrue(result.isEmpty())
        assertEquals(0, conn.snapshot().tracks.size)
        assertEquals("1", conn.snapshot().initialized)
    }

    @Test
    fun normalSongsAreIndexedAndFingerprintUpdated() = withDatabase { _, store ->
        val rows = listOf(audioRow(1L, "晴天"), audioRow(2L, "稻香"))
        val c = coordinator(queryPort({ MediaStoreAudioQueryOutcome.Rows(rows) }), store)
        val result = c.refreshDatabase(isActive = { true })
        assertEquals(2, result.size)
        assertEquals(mediaFingerprint(rows), store.indexMeta(INDEX_KEY_FINGERPRINT))
    }

    @Test
    fun cancelledScanDoesNotWritePartialIndex() = withDatabase { conn, store ->
        seedExistingIndex(conn, store)
        val before = conn.snapshot()
        val rows = listOf(audioRow(1L, "新歌"), audioRow(2L, "另一首"))
        val c = coordinator(queryPort({ MediaStoreAudioQueryOutcome.Rows(rows) }), store, active = { false })
        c.refreshDatabase(isActive = { false })
        assertEquals(before, conn.snapshot())
    }

    @Test
    fun coverQueryFailureDoesNotAffectSongIndex() = withDatabase { _, store ->
        val rows = listOf(audioRow(7L, "夜曲"))
        val c = coordinator(
            query = queryPort({ MediaStoreAudioQueryOutcome.Rows(rows) }),
            store = store,
            coverQuery = { throw SecurityException("images permission revoked") },
        )
        val result = c.refreshDatabase(isActive = { true })
        assertEquals(1, result.size)
        assertEquals("夜曲", result.first().title)
    }
}
