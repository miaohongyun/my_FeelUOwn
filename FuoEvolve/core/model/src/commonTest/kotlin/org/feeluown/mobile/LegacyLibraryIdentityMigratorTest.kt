package org.feeluown.mobile

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LegacyLibraryIdentityMigratorTest {
    private fun candidate(
        providerId: String,
        trackId: String,
        title: String,
        artist: String = "周杰伦",
        album: String = "叶惠美",
        isrc: String? = null,
        durationMs: Long = 269_000L,
        isPreview: Boolean = false,
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = listOf(ArtistRef(name = artist)),
        album = album,
        durationMs = durationMs,
        isrc = isrc,
        source = SourceTrackRef(
            providerId = providerId,
            trackId = trackId,
            isFullTrack = !isPreview,
            isPreview = isPreview,
        ),
        capability = SourceCapabilityDeclaration(providerId = providerId),
    )

    private val c1 = candidate("netease", "1001", "晴天", isrc = "TWA000300001")
    private val c1Qq = candidate("qqmusic", "qq-1001", "晴天 (正式版)", isrc = "TWA000300001")
    private val c2 = candidate("netease", "1002", "夜曲", album = "十一月的萧邦", isrc = null)
    private val c3 = candidate("netease", "1003", "稻香", isrc = "TWA000300003")
    private val c1DupRecording = candidate("kuwo", "kw-1001", "晴天", isrc = "TWA000300099")
    private val ambiguousA = candidate("netease", "dup-9", "歌A", artist = "歌手甲", isrc = "TWA000300011")
    private val ambiguousB = candidate("qqmusic", "dup-9", "歌B", artist = "歌手乙", isrc = "TWA000300012")

    private val allCandidates = listOf(c1, c1Qq, c2, c3, c1DupRecording, ambiguousA, ambiguousB)
    private val bindings = mapOf(
        "local-history-entry-77" to "netease:1002",
        "custom-fav-uuid-1" to "netease:1003",
        "broken-binding" to "netease:not-exist",
    )

    private fun legacyV1Of(candidate: CatalogTrackCandidate): String =
        StableCatalogIdentityResolver.resolve(listOf(candidate)).legacyId

    @Test
    fun favoritesPlaylistAndHistoryMigrateWithoutAnyRecordLoss() {
        val favorites = listOf("netease:1001", "1002", "custom-fav-uuid-1", "ghost-404", "dup-9")
        val playlist = listOf("netease:1001", "netease:1001", "qqmusic:qq-1001", legacyV1Of(c3), "broken-binding")
        val c1LegacyId = legacyV1Of(c1)
        val history = listOf("local-history-entry-77", "ct-not-found-99", c1LegacyId, "netease:1003")

        listOf(favorites, playlist, history).forEach { oldKeys ->
            val result = LegacyLibraryIdentityMigrator.migrateKeys(oldKeys, allCandidates, bindings)
            assertEquals(oldKeys, result.preservedOriginalKeys, "所有原键必须按序保留")
            assertEquals(oldKeys.size, result.mappings.size)

            result.mappings.filter { it.status == LegacyMigrationStatus.MIGRATED }.forEach { mapping ->
                assertTrue(mapping.recordingKey.startsWith("lib-rec-"), "录音键应统一前缀: ${mapping.recordingKey}")
                assertTrue(mapping.playbackResourceKey.startsWith("lib-play-"), "播放键应统一前缀: ${mapping.playbackResourceKey}")
                assertTrue(mapping.confidence in 0.0..1.0)
            }
            result.mappings.filter {
                it.status == LegacyMigrationStatus.UNRESOLVED || it.status == LegacyMigrationStatus.CONFLICT
            }.forEach { mapping ->
                assertEquals(mapping.legacyKey, mapping.recordingKey)
                assertEquals(mapping.legacyKey, mapping.playbackResourceKey)
            }
        }

        // 旧收藏：精确引用、唯一纯 trackId、显式绑定、未识别、冲突
        val favResult = LegacyLibraryIdentityMigrator.migrateKeys(favorites, allCandidates, bindings)
        val exact = favResult.mappings[0]
        assertEquals(LibraryTrackIdentityResolver.resolveCandidate(c1).recordingKey, exact.recordingKey)
        assertEquals(LibraryTrackIdentityResolver.playbackResourceKeyFor("netease", "1001", false), exact.playbackResourceKey)
        assertFalse(exact.isProvisional)
        assertEquals(0.99, exact.confidence, 0.0001)

        val bare = favResult.mappings[1]
        assertTrue(bare.recordingKey.startsWith("lib-rec-meta-"))
        assertTrue(bare.isProvisional)

        val customBinding = favResult.mappings[2]
        assertEquals(LibraryTrackIdentityResolver.resolveCandidate(c3).recordingKey, customBinding.recordingKey)
        assertEquals(listOf("ghost-404"), favResult.unresolvedKeys)
        assertEquals(setOf("dup-9"), favResult.conflictItems.map { it.legacyKey }.toSet())

        // 旧歌单：跨来源同一录音归并到同一录音键但播放键不同，重复行不丢，ct- 冲突不强行合并
        val listResult = LegacyLibraryIdentityMigrator.migrateKeys(playlist, allCandidates, bindings)
        val byNetease = listResult.mappings[0]
        val byQq = listResult.mappings[2]
        assertEquals(byNetease.recordingKey, byQq.recordingKey)
        assertNotEquals(byNetease.playbackResourceKey, byQq.playbackResourceKey)
        assertEquals(listResult.mappings[0], listResult.mappings[1])
        val ctMapping = listResult.mappings[3]
        assertEquals(LibraryTrackIdentityResolver.resolveCandidate(c3).recordingKey, ctMapping.recordingKey)
        assertTrue(ctMapping.isProvisional)
        assertTrue("broken-binding" in listResult.conflictItems.map { it.legacyKey })

        // 旧历史：ct- 标题 ID 对应多首不同 ISRC 录音时判冲突并原样保留
        val historyResult = LegacyLibraryIdentityMigrator.migrateKeys(history, allCandidates, bindings)
        assertTrue(c1LegacyId in historyResult.conflictItems.map { it.legacyKey })
        assertTrue("ct-not-found-99" in historyResult.unresolvedKeys)
        val boundHistory = historyResult.mappings.first { it.legacyKey == "local-history-entry-77" }
        assertEquals(LibraryTrackIdentityResolver.resolveCandidate(c2).recordingKey, boundHistory.recordingKey)
        assertEquals(LibraryTrackIdentityResolver.playbackResourceKeyFor("netease", "1002", false), boundHistory.playbackResourceKey)
    }

    @Test
    fun migrationIsIdempotentAcrossRerunsAndSerialization() {
        val input = LegacyLibraryMigrationRequest(
            legacyKeys = listOf(
                "netease:1001", "1002", legacyV1Of(c3), "local-history-entry-77",
                "ghost-404", "dup-9", "broken-binding", legacyV1Of(c1),
            ),
            candidates = allCandidates,
            explicitBindings = bindings,
        )
        val first = LegacyLibraryIdentityMigrator.migrate(input)
        val second = LegacyLibraryIdentityMigrator.migrate(input)
        assertEquals(first, second)

        // 从上次结果重跑：完全相同，不生成新 ID
        val remigrated = LegacyLibraryIdentityMigrator.remigrate(first, allCandidates, bindings)
        assertEquals(first, remigrated)

        // 直接把已迁移的 lib-rec-* 键当作输入再跑：保持原键不二次派生
        val libKeys = first.mappings.map { it.recordingKey }.filter { it.startsWith("lib-rec-") }
        assertTrue(libKeys.isNotEmpty())
        val alreadyPass = LegacyLibraryIdentityMigrator.migrateKeys(libKeys, allCandidates)
        assertEquals(libKeys, alreadyPass.mappings.map { it.recordingKey })
        assertTrue(alreadyPass.mappings.all { it.status == LegacyMigrationStatus.ALREADY_MIGRATED })
        assertTrue(alreadyPass.mappings.none { it.recordingKey.contains("lib-rec-lib-rec") })

        // 序列化往返一致
        val json = Json.encodeToString(first)
        val decoded = Json.decodeFromString<LegacyLibraryMigrationResult>(json)
        assertEquals(first, decoded)
        assertEquals(first.preservedOriginalKeys, decoded.preservedOriginalKeys)
    }
}
