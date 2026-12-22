package org.feeluown.mobile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.17-I：安装升级数据兼容性守卫。
 *
 * 升级不能删除用户已有数据：本地音乐库迁移禁止 DROP TABLE，数据库文件名与版本保持稳定，
 * 设置恢复链路必须保留「主快照 → 备份 → 旧版 SharedPreferences」三级回退。
 */
class DataUpgradeSafetyTest {
    private val projectRoot = findProjectRoot()

    @Test
    fun productionMigrationCodeNeverDropsTables() {
        val mainSources = File(projectRoot, "androidApp/src/main/kotlin")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        assertTrue(mainSources.isNotEmpty(), "未找到 Android 主源码")
        mainSources.forEach { source ->
            val text = source.readText()
            assertFalse(
                text.contains("DROP TABLE", ignoreCase = true),
                "升级路径不得删除用户表：${source.relativeTo(projectRoot)}",
            )
        }
    }

    @Test
    fun localMusicDatabasesKeepStableFileNamesAndVersions() {
        val indexedRepository = readText(
            "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidIndexedLocalMusicRepository.kt",
        )
        assertTrue(indexedRepository.contains("INDEX_DATABASE_NAME = \"local_music_index_v3.db\""))
        assertTrue(indexedRepository.contains("INDEX_DATABASE_VERSION = 3"))

        val legacyRepository = readText(
            "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidLocalMusicRepository.kt",
        )
        assertTrue(legacyRepository.contains("DATABASE_NAME = \"local_music.db\""))
        assertTrue(legacyRepository.contains("DATABASE_VERSION = 3"))

        val migrationSupport = readText(
            "androidApp/src/main/kotlin/org/feeluown/mobile/LocalMusicMigrationSupport.kt",
        )
        assertTrue(migrationSupport.contains("ensureSchema"), "索引库与旧库必须共用幂等建表/迁移入口")
    }

    @Test
    fun settingsRecoveryKeepsPrimaryBackupAndLegacyFallback() {
        val repository = readText("shared/src/commonMain/kotlin/org/feeluown/mobile/app/AppSettingsRepository.kt")
        assertTrue(repository.contains("store.readBackup()"), "设置主快照损坏时必须尝试备份快照")
        assertTrue(repository.contains("legacyLoader"), "备份缺失时必须回退旧版设置")
        assertTrue(repository.contains("preserveCorrupted()"), "损坏快照必须先保留再恢复")
        assertTrue(repository.contains("hasLegacySettings()"), "旧存储为空时不得误判为恢复成功")

        val credentialStore = readText(
            "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidProviderCredentialStore.kt",
        )
        assertTrue(credentialStore.contains("migrateLegacyIfNeeded"), "旧 Cookie 输入必须可迁移到加密凭据存储")
        assertTrue(credentialStore.contains("AndroidKeyStore"), "新凭据必须由 Android Keystore 加密保护")
    }

    private fun readText(relativePath: String): String = File(projectRoot, relativePath).readText()

    private fun findProjectRoot(): File {
        var current: File? = File(System.getProperty("user.dir")).absoluteFile
        while (current != null) {
            if (File(current, "androidApp/build.gradle.kts").isFile) return current
            current = current.parentFile
        }
        error("无法定位项目根目录（从 ${System.getProperty("user.dir")} 向上查找）")
    }
}
