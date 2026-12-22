package org.feeluown.mobile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.17-I：发布配置静态审计。
 *
 * 直接读取构建脚本、Manifest、备份规则与网络安全配置，把「发布包不能退化的约束」变成可执行的测试：
 * 版本号可复现、Release 开启 R8/资源压缩、缺签名时不回退 Debug 签名、权限集合与产品功能一致、
 * 备份排除凭据、网络安全配置不放宽 TLS 信任。
 */
class ReleaseConfigurationAuditTest {
    private val projectRoot = findProjectRoot()
    private val buildScript = readText("androidApp/build.gradle.kts")
    private val manifest = readText("androidApp/src/main/AndroidManifest.xml")

    @Test
    fun versionNameDoesNotDependOnUncommittedWorkingTree() {
        // --dirty 会让同一提交在有未提交改动时产生不同 versionName，破坏发布可复现性。
        val executableLines = buildScript.lineSequence()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        assertFalse(executableLines.contains("--dirty"), "versionName 不得使用 git --dirty")
        assertTrue(buildScript.contains("FUO_VERSION_NAME"), "必须支持显式 versionName 覆盖")
        assertTrue(buildScript.contains("githubRefType == \"tag\""), "CI tag 发布必须校验版本号格式")
        assertTrue(buildScript.contains("releaseVersionPattern"), "发布 tag 必须是 3/4 段数字版本")
    }

    @Test
    fun versionCodeSupportsExplicitOverrideAndNeverFallsBackToZero() {
        assertTrue(buildScript.contains("FUO_VERSION_CODE"), "必须支持显式 versionCode 覆盖")
        assertTrue(buildScript.contains("rev-list"), "默认 versionCode 必须基于提交计数")
        assertTrue(buildScript.contains("takeIf { it > 0 }"), "versionCode 回退必须保证正数")
        assertTrue(buildScript.contains("?: 1"), "versionCode 最终回退不得为 0")
    }

    @Test
    fun releaseBuildEnablesMinificationAndResourceShrinking() {
        val release = namedBlock(buildScript, "release")
        assertTrue(release.contains("isMinifyEnabled = true"), "Release 必须开启 R8")
        assertTrue(release.contains("isShrinkResources = true"), "Release 必须开启资源压缩")
        assertTrue(release.contains("proguard-android-optimize.txt"), "Release 必须使用优化 ProGuard 规则")
    }

    @Test
    fun releaseNeverFallsBackToDebugSigningWhenFuoSigningIsMissing() {
        val release = namedBlock(buildScript, "release")
        assertFalse(
            release.contains("signingConfigs.getByName(\"debug\")"),
            "Release 缺正式签名时不得回退 Debug 签名",
        )
        assertTrue(release.contains("if (hasFuoSigningConfig)"), "Release 只在正式签名齐全时设置签名")
        assertTrue(release.contains("signingConfigs.getByName(\"fuo\")"), "Release 使用 fuo 签名配置")
        assertTrue(buildScript.contains(".all { !it.isNullOrBlank() }"), "签名四要素必须全部非空")
    }

    @Test
    fun manifestDeclaresExactlyTheAuditedPermissionSet() {
        val actual = parseManifestPermissions(manifest)
        val expected = mapOf(
            "android.permission.INTERNET" to null,
            "android.permission.ACCESS_NETWORK_STATE" to null,
            "android.permission.ACCESS_WIFI_STATE" to null,
            "android.permission.CHANGE_WIFI_MULTICAST_STATE" to null,
            "android.permission.FOREGROUND_SERVICE" to null,
            "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" to null,
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC" to null,
            "android.permission.POST_NOTIFICATIONS" to null,
            "android.permission.REQUEST_INSTALL_PACKAGES" to null,
            "android.permission.RECORD_AUDIO" to null,
            "android.permission.READ_MEDIA_AUDIO" to null,
            "android.permission.READ_MEDIA_IMAGES" to null,
            "android.permission.READ_EXTERNAL_STORAGE" to "32",
            "android.permission.WRITE_EXTERNAL_STORAGE" to "28",
            "android.permission.BYDAUTO_INSTRUMENT_COMMON" to null,
            "android.permission.BYDAUTO_INSTRUMENT_GET" to null,
            "android.permission.BYDAUTO_INSTRUMENT_SET" to null,
        )
        assertEquals(expected, actual)
    }

    @Test
    fun everyDeclaredPermissionIsBackedByAProductFeature() {
        val featureEvidence = mapOf(
            "android.permission.RECORD_AUDIO" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidAudioRecognitionRepository.kt" to "RECORD_AUDIO"
                ),
            "android.permission.REQUEST_INSTALL_PACKAGES" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/update/AndroidAppUpdateController.kt" to "canRequestPackageInstalls"
                ),
            "android.permission.CHANGE_WIFI_MULTICAST_STATE" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidCastDiscovery.kt" to "createMulticastLock"
                ),
            "android.permission.ACCESS_WIFI_STATE" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidCastDiscovery.kt" to "WifiManager"
                ),
            "android.permission.POST_NOTIFICATIONS" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidOAuthDeviceCodeAssistant.kt" to "POST_NOTIFICATIONS"
                ),
            "android.permission.READ_MEDIA_AUDIO" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/MainActivity.kt" to "READ_MEDIA_AUDIO"
                ),
            "android.permission.READ_MEDIA_IMAGES" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/MainActivity.kt" to "READ_MEDIA_IMAGES"
                ),
            "android.permission.READ_EXTERNAL_STORAGE" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/MainActivity.kt" to "READ_EXTERNAL_STORAGE"
                ),
            "android.permission.WRITE_EXTERNAL_STORAGE" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/update/AndroidAppUpdateController.kt" to "WRITE_EXTERNAL_STORAGE"
                ),
            "android.permission.ACCESS_NETWORK_STATE" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/AndroidAppContainer.kt" to "ConnectivityManager"
                ),
            "android.permission.BYDAUTO_INSTRUMENT_COMMON" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/BydInstrumentPermissions.kt" to "BYDAUTO_INSTRUMENT_COMMON"
                ),
            "android.permission.BYDAUTO_INSTRUMENT_GET" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/BydInstrumentPermissions.kt" to "BYDAUTO_INSTRUMENT_GET"
                ),
            "android.permission.BYDAUTO_INSTRUMENT_SET" to (
                "androidApp/src/main/kotlin/org/feeluown/mobile/BydInstrumentPermissions.kt" to "BYDAUTO_INSTRUMENT_SET"
                ),
        )
        featureEvidence.forEach { (permission, evidence) ->
            val (relativePath, needle) = evidence
            val source = readText(relativePath)
            assertTrue(
                source.contains(needle),
                "$permission 缺少产品功能证据：$relativePath 未引用 $needle",
            )
        }
        // 前台服务类型必须在 Manifest 中与权限声明对应。
        assertTrue(manifest.contains("android:foregroundServiceType=\"mediaPlayback\""))
        assertTrue(manifest.contains("android:foregroundServiceType=\"dataSync\""))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"))
    }

    @Test
    fun manifestReferencesBackupRulesAndBackupRulesExcludeCredentials() {
        assertTrue(manifest.contains("android:fullBackupContent=\"@xml/full_backup_content\""))
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))

        val fullBackup = readText("androidApp/src/main/res/xml/full_backup_content.xml")
        val extraction = readText("androidApp/src/main/res/xml/data_extraction_rules.xml")
        val sensitiveExcludes = listOf(
            "<exclude domain=\"sharedpref\" path=\"provider_credentials_v2.xml\" />",
            "<exclude domain=\"sharedpref\" path=\"fuo_playback_queue.xml\" />",
            "<exclude domain=\"sharedpref\" path=\"fuo_playback_resume.xml\" />",
            "<exclude domain=\"sharedpref\" path=\"fuo_app_update_state.xml\" />",
            "<exclude domain=\"file\" path=\"provider_http_cache.json\" />",
        )
        sensitiveExcludes.forEach { rule ->
            assertTrue(fullBackup.contains(rule), "Android 11 及以下备份规则缺少：$rule")
            assertEquals(
                2,
                extraction.split(rule).size - 1,
                "Android 12+ 云备份与设备迁移都必须排除：$rule",
            )
        }
        // 用户设置与歌单属于可迁移数据，不能被误排除。
        assertFalse(fullBackup.contains("fuo_settings.xml"))
        assertFalse(extraction.contains("fuo_settings.xml"))
        assertFalse(fullBackup.contains("fuo_playlists"))
    }

    @Test
    fun networkSecurityConfigKeepsSystemTrustAndDoesNotAddUserCertificates() {
        val config = readText("androidApp/src/main/res/xml/network_security_config.xml")
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertFalse(config.contains("src=\"user\""), "不得信任用户安装的 CA")
        assertFalse(config.contains("src=\"raw\""), "不得信任应用内打包的 CA")
        assertFalse(config.contains("<trust-anchors"), "不得覆盖系统信任锚")
        // 局域网自建曲库（Navidrome/Alist/WebDAV）依赖 http://IP:port，明文开关必须保留在 base-config。
        assertTrue(config.contains("<base-config cleartextTrafficPermitted=\"true\" />"))
    }

    @Test
    fun manifestDoesNotEnableDebuggableReleaseFlags() {
        assertFalse(manifest.contains("android:debuggable=\"true\""))
        assertFalse(manifest.contains("android:usesCleartextTraffic=\"true\""))
        assertTrue(manifest.contains("android:allowBackup=\"true\""))
    }

    private fun parseManifestPermissions(xml: String): Map<String, String?> {
        val regex = Regex(
            """<uses-permission\s+android:name="([^"]+)"(?:\s+android:maxSdkVersion="(\d+)")?\s*/>""",
        )
        return regex.findAll(xml).associate { match ->
            match.groupValues[1] to match.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
        }
    }

    private fun namedBlock(source: String, name: String): String {
        val header = Regex("""(?m)^\s*$name\s*\{""").find(source)
            ?: error("缺少配置块：$name")
        val open = source.indexOf('{', header.range.first)
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, index)
                }
            }
        }
        error("配置块未闭合：$name")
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
