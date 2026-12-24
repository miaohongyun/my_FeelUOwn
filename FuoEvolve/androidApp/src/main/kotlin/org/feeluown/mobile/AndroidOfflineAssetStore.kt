package org.feeluown.mobile

import android.content.Context
import org.json.JSONObject

/** 离线资产存储端口：便于包装层与对账逻辑在 JVM 单测中注入纯内存实现。 */
internal interface OfflineAssetStoreGateway : OfflineAssetIndexPort {
    fun findById(assetId: String): OfflineAsset?
    fun findByLocalUri(localUri: String): OfflineAsset?
    fun findByTrack(track: MusicTrack): OfflineAsset?
    override fun removeByLocalUri(localUri: String)
}

internal class AndroidOfflineAssetStore(context: Context) : OfflineAssetStoreGateway {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    override fun all(): List<OfflineAsset> {
        return preferences.all.entries.mapNotNull { (key, value) ->
            if (!key.startsWith(ASSET_KEY_PREFIX)) return@mapNotNull null
            (value as? String)?.let { raw -> runCatching { JSONObject(raw).toOfflineAsset() }.getOrNull() }
        }
    }

    override fun findById(assetId: String): OfflineAsset? {
        return read(assetId)
    }

    override fun findByLocalUri(localUri: String): OfflineAsset? {
        return all().firstOrNull { it.localUri == localUri }
    }

    override fun findByTrack(track: MusicTrack): OfflineAsset? {
        track.localUri?.let(::findByLocalUri)?.let { return it }
        return read(offlineAssetId(track))
            ?: all().firstOrNull { it.providerTrackId == track.id && it.source == track.source }
    }

    override fun upsert(asset: OfflineAsset) {
        preferences.edit()
            .putString(assetKey(asset.id), asset.toJson().toString())
            // K6.15：下载完成后资产清单同步落盘，避免进程退出后出现“文件在、列表里没有”。
            .commit()
    }

    override fun remove(assetId: String) {
        preferences.edit().remove(assetKey(assetId)).commit()
    }

    override fun removeByLocalUri(localUri: String) {
        val editor = preferences.edit()
        var changed = false
        all().filter { it.localUri == localUri }.forEach { asset ->
            editor.remove(assetKey(asset.id))
            changed = true
        }
        if (changed) editor.commit()
    }

    private fun read(assetId: String): OfflineAsset? {
        val raw = preferences.getString(assetKey(assetId), null) ?: return null
        return runCatching { JSONObject(raw).toOfflineAsset() }.getOrNull()
    }

    private fun assetKey(assetId: String): String = "$ASSET_KEY_PREFIX$assetId"

    private companion object {
        private const val PREFERENCES_NAME = "offline_assets"
        private const val ASSET_KEY_PREFIX = "asset:"
    }
}

private fun OfflineAsset.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("providerTrackId", providerTrackId)
    .put("providerId", providerId ?: "")
    .put("providerName", providerName ?: "")
    .put("source", source)
    .put("title", title)
    .put("artists", artists)
    .put("album", album)
    .put("localUri", localUri)
    .put("coverUrl", coverUrl ?: "")
    .put("durationMs", durationMs ?: 0)
    .put("fileSize", fileSize)
    .put("audioQuality", audioQuality ?: "")
    .put("createdAt", createdAt)

private fun JSONObject.toOfflineAsset(): OfflineAsset = OfflineAsset(
    id = getString("id"),
    providerTrackId = getString("providerTrackId"),
    providerId = optString("providerId").takeIf { it.isNotBlank() },
    providerName = optString("providerName").takeIf { it.isNotBlank() },
    source = optString("source"),
    title = optString("title"),
    artists = optString("artists"),
    album = optString("album"),
    localUri = getString("localUri"),
    coverUrl = optString("coverUrl").takeIf { it.isNotBlank() },
    durationMs = optLong("durationMs").takeIf { it > 0 },
    fileSize = optLong("fileSize"),
    audioQuality = optString("audioQuality").takeIf { it.isNotBlank() },
    createdAt = optLong("createdAt"),
)
