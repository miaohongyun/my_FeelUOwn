package org.feeluown.mobile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * K6.17-G：权限被拒绝后的恢复入口守卫。
 *
 * 用户首次拒绝音频权限后应能再次申请；若已被永久拒绝（系统不再弹窗），必须跳转系统应用设置页，
 * 否则「授权」按钮会变成无响应的死路。返回应用时由 ON_RESUME 重新检查权限并自动恢复扫描。
 */
class PermissionRecoveryContractTest {
    private val mainActivity = readText("androidApp/src/main/kotlin/org/feeluown/mobile/MainActivity.kt")

    @Test
    fun permanentlyDeniedAudioPermissionFallsBackToSystemSettings() {
        assertTrue(mainActivity.contains("audioPermissionDenied"), "必须记录音频权限是否被拒绝过")
        assertTrue(
            mainActivity.contains("shouldShowRequestPermissionRationale"),
            "必须区分可再次弹窗与永久拒绝",
        )
        assertTrue(
            mainActivity.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS"),
            "永久拒绝后必须能跳转系统应用设置页",
        )
        assertTrue(
            mainActivity.contains("if (hasAudioPermission) audioPermissionDenied = false"),
            "从系统设置授权返回后必须清除拒绝状态",
        )
    }

    private fun readText(relativePath: String): String {
        var current: File? = File(System.getProperty("user.dir")).absoluteFile
        while (current != null) {
            if (File(current, "androidApp/build.gradle.kts").isFile) {
                return File(current, relativePath).readText()
            }
            current = current.parentFile
        }
        error("无法定位项目根目录")
    }
}
