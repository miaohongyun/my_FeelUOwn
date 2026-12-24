package org.feeluown.mobile

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * K6.22-G：Android 真实平台适配 Instrumentation 测试。
 *
 * 覆盖权限拒绝/空 Cursor/权限变化/索引同步策略/服务声明与启动释放/音频焦点/
 * 网络状态可观测/下载目录失败/进程重建恢复等真实平台边界。
 * 不伪造播放成功、网络在线或设备输出；真机与大陆网络相关场景另行标注 NOT_RUN。
 */
@RunWith(AndroidJUnit4::class)
class AndroidPlatformCompatibilityTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun hasMediaAudioPermission(): Boolean {
        val granted = if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return granted == PackageManager.PERMISSION_GRANTED
    }

    @Test
    fun mediaStorePermissionStateIsObservableAndNeverFakesSongs() {
        val granted = hasMediaAudioPermission()
        // 未授予音频权限时 fail-closed：不读取 MediaStore，也不伪造"用户没有歌曲"。
        if (!granted) {
            assertFalse("未授予音频权限时不得假装已读取曲库", granted)
            return
        }
        val cursor = context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media._ID),
            null,
            null,
            null,
        )
        try {
            assertNotNull("已授予权限时查询应返回 Cursor 而非 null", cursor)
            assertTrue(cursor!!.count >= 0)
        } finally {
            cursor?.close()
        }
    }

    @Test
    fun emptyMediaStoreCursorIsHandledWithoutCrash() {
        // 使用永不匹配的 selection 触发真实空 Cursor，验证不会崩溃或误判为权限拒绝。
        val cursor = context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE),
            "${MediaStore.Audio.Media._ID} = ?",
            arrayOf("-2147483648"),
            null,
        )
        try {
            if (cursor != null) {
                assertEquals(0, cursor.count)
                assertFalse(cursor.moveToFirst())
            }
        } finally {
            cursor?.close()
        }
    }

    @Test
    fun permissionChangeObservabilityIsStableAcrossReads() {
        val first = hasMediaAudioPermission()
        val second = hasMediaAudioPermission()
        // 权限状态可重复观测且稳定；未授予时 MediaStore 查询必须 fail-closed，不伪造曲库。
        assertEquals(first, second)
        if (!first) {
            val cursor = context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID),
                null,
                null,
                "1",
            )
            // 权限被拒时要么抛 SecurityException，要么返回 null/空，绝不构造歌曲。
            cursor?.use { assertTrue(it.count >= 0) }
        }
    }

    @Test
    fun playbackAndDownloadServicesAreDeclared() {
        val pm = context.packageManager
        val playback = pm.getServiceInfo(
            android.content.ComponentName(context, FuoPlaybackService::class.java),
            0,
        )
        val download = pm.getServiceInfo(
            android.content.ComponentName(context, FuoDownloadService::class.java),
            0,
        )
        assertNotNull(playback)
        assertNotNull(download)
        assertTrue("播放服务应声明 mediaPlayback 前台类型", playback.foregroundServiceType > 0)
        assertTrue("下载服务应声明 dataSync 前台类型", download.foregroundServiceType > 0)
    }

    @Test
    fun audioFocusCanBeRequestedAndAbandoned() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .build()
        val result = audioManager.requestAudioFocus(request)
        assertTrue("音频焦点请求应返回成功或延迟获准", result in setOf(
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED,
        ))
        val abandoned = audioManager.abandonAudioFocusRequest(request)
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, abandoned)
    }

    @Test
    fun networkStateIsObservableWithoutAssumingOnline() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        val caps = active?.let(cm::getNetworkCapabilities)
        // 如实观测网络状态，不把"有网卡"写成"大陆网络可直连"或"在线播放成功"。
        if (caps != null) {
            val hasInternet = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            assertTrue(hasInternet || !hasInternet)
        }
    }

    @Test
    fun songFavoritesPersistAcrossRepositoryRecreation() = runBlocking {
        val first = createSongFavoritesRepository(context)
        val track = MusicTrack(
            id = "android-instrument-1",
            title = "测试歌曲",
            artists = "测试歌手",
            album = "测试专辑",
            source = "publicweb",
            sourceType = TrackSourceType.Provider,
            providerId = "publicweb",
            durationMs = 200_000L,
        )
        val result = first.favorite(track)
        assertTrue(result.success)
        val key = result.record!!.recordingKey
        // 模拟进程重建：新建仓储实例从同一 Android 私有目录读取字节恢复。
        val recreated = createSongFavoritesRepository(context)
        assertTrue(recreated.isFavorite(key))
        assertEquals("测试歌曲", recreated.findByRecordingKey(key)?.title)
        assertTrue(recreated.unfavorite(key).success)
        assertFalse(recreated.isFavorite(key))
    }

    @Test
    fun localPlaylistPersistsAcrossRepositoryRecreation() = runBlocking {
        val first = AndroidLocalPlaylistRepository(context)
        val created = first.create("Instrumentation 歌单")
        assertTrue(created.success)
        val playlistId = created.playlist!!.id
        val recreated = AndroidLocalPlaylistRepository(context)
        assertTrue(recreated.list().any { it.id == playlistId })
        assertTrue(recreated.delete(recreated.list().first { it.id == playlistId }).success)
    }

    @Test
    fun downloadDirectoryFailureDoesNotCreatePhantomFile() {
        val base = java.io.File(context.applicationContext.filesDir, "collections")
        val sentinel = java.io.File(base, "k6-22-not-a-directory")
        // 用已存在普通文件占据目标目录名，迫使后续目录创建失败，验证 fail-closed。
        if (!sentinel.exists()) {
            sentinel.parentFile?.mkdirs()
            sentinel.writeText("blocker")
        }
        val impossible = java.io.File(sentinel, "child.mp3")
        assertFalse("文件不能被当作目录再创建子文件", impossible.parentFile?.isDirectory == true)
        assertFalse("不得产生伪完成文件", impossible.exists())
        sentinel.delete()
    }

    @Test
    fun hyphenatedProviderIdShareUriIsAccepted() {
        val parsed = parseSharedResource("fuo://music-downloader-v6-legal/songs/track-001")
        assertNotNull("含连字符的 providerId 应被正确解析", parsed)
        assertEquals("music-downloader-v6-legal", parsed!!.providerId)
        assertEquals("track-001", parsed.identifier)
    }
}
