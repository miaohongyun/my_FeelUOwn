package org.feeluown.mobile.persistence.listening

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.ListeningHistoryRecord
import org.feeluown.mobile.ListeningResourceRelation
import org.feeluown.mobile.ListeningResourceRelationType
import org.feeluown.mobile.ListeningResourceSnapshot
import org.feeluown.mobile.ListeningResourceType
import org.feeluown.mobile.ListeningStartReason
import org.feeluown.mobile.deleteListeningSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** K6.22-D：SQLite 真实文件单条删除、清空与重启后一致性测试。 */
class ListeningHistoryDeletionTest {
    private fun tempDatabase(): Pair<Path, Path> {
        val dir = Files.createTempDirectory("k622-listening-delete")
        return dir to dir.resolve("listening_history.db")
    }

    private fun cleanup(dir: Path) {
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private fun record(sessionKey: String, title: String, playedMs: Long): ListeningHistoryRecord {
        val resource = ListeningResourceSnapshot(
            resourceKey = "Track:10:provider-a:$sessionKey",
            type = ListeningResourceType.Track,
            sourceId = "provider-a",
            sourceResourceId = sessionKey,
            title = title,
            subtitle = "朴树",
            metadataJson = "{\"recordingKey\":\"lib-rec-meta-$sessionKey\",\"isPreview\":false}",
        )
        return ListeningHistoryRecord(
            sessionKey = sessionKey,
            primaryResourceKey = resource.resourceKey,
            startedAtMillis = 1_000L,
            playedMs = playedMs,
            qualified = playedMs >= 30_000L,
            startReason = ListeningStartReason.UserSelection,
            resources = listOf(
                ListeningResourceRelation(resource, ListeningResourceRelationType.Primary),
            ),
            updatedAtMillis = 2_000L,
        )
    }

    @Test
    fun deletesSingleSessionWithoutAffectingOthersAndSurvivesReopen() = runBlocking {
        val (dir, database) = tempDatabase()
        try {
            val store = SqlDelightListeningHistoryStore(DesktopListeningHistoryDriverFactory(database))
            store.upsert(record("session-1", "平凡之路", 120_000L))
            store.upsert(record("session-2", "晴天", 90_000L))
            store.upsert(record("session-3", "青花瓷", 5_000L))
            assertEquals(3L, store.eventCount())

            assertTrue(store.deleteListeningSession("session-2"))
            assertEquals(2L, store.eventCount())
            assertEquals(
                listOf("session-1", "session-3"),
                store.recentEvents().map { it.sessionKey }.sorted(),
            )
            // 幂等删除不报错也不影响其他会话。
            assertTrue(store.deleteListeningSession("session-2"))
            assertEquals(2L, store.eventCount())

            // 重新打开同一 SQLite 文件，删除结果已持久化。
            val reopened = SqlDelightListeningHistoryStore(DesktopListeningHistoryDriverFactory(database))
            assertEquals(2L, reopened.eventCount())
            assertEquals(listOf("session-1", "session-3"), reopened.recentEvents().map { it.sessionKey }.sorted())
            assertTrue(reopened.recentEvents().any { it.metadataOrEmpty().contains("lib-rec-meta-") })
        } finally {
            cleanup(dir)
        }
    }

    private fun org.feeluown.mobile.ListeningHistoryEvent.metadataOrEmpty(): String =
        primaryResource.metadataJson.orEmpty()
}
