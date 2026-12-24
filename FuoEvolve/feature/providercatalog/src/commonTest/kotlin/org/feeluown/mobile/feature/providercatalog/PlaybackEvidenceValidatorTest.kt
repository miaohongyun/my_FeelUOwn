package org.feeluown.mobile.feature.providercatalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackEvidenceValidatorTest {
    private fun verifiedRecord(
        stage: PlaybackEvidenceStage,
        description: String = "${stage.name} 实测记录",
    ) = StageEvidenceRecord(
        stage = stage,
        description = description,
        verified = true,
        evidenceHash = "sha256:${stage.name.lowercase()}-hash",
        timestamp = "2026-12-24T09:00:00Z",
    )

    private fun chain(vararg records: StageEvidenceRecord) = TrackEvidenceChain(
        sampleId = "cn-sample-001",
        recordingKey = "recording:artist-title-001",
        licenseClass = CatalogAdmissionClass.A,
        category = ChineseSampleCategory.CHINESE_POP,
        records = records.toList(),
    )

    @Test
    fun playbackEvidenceStageContainsExactEightValuesInOrder() {
        assertEquals(
            listOf(
                "SEARCH_MATCHED",
                "STREAM_URL_RESOLVED",
                "STREAM_VERIFIED",
                "DECODE_VERIFIED",
                "PLAYER_PLAYBACK_VERIFIED",
                "DEVICE_OUTPUT_VERIFIED",
                "LOSSLESS_FORMAT_ONLY",
                "LOSSLESS_VERIFIED",
            ),
            PlaybackEvidenceStage.entries.map { it.name },
        )
    }

    @Test
    fun chineseSampleCategoryCoversRequiredNineCategories() {
        val names = ChineseSampleCategory.entries.map { it.name }.toSet()
        assertTrue(
            setOf(
                "CHINESE_POP",
                "CLASSIC_CHINESE",
                "CHINESE_ROCK",
                "FOLK",
                "CANTONESE",
                "MANDARIN_COVER",
                "INSTRUMENTAL",
                "LIVE_VERSION",
                "RELEASE_EDITION",
            ).all { it in names },
        )
    }

    @Test
    fun searchMatchedDoesNotImplyStreamUrlOrStreamVerified() {
        val c = chain(verifiedRecord(PlaybackEvidenceStage.SEARCH_MATCHED))
        assertTrue(PlaybackEvidenceValidator.canClaim(c, PlaybackEvidenceStage.SEARCH_MATCHED))
        assertFalse(PlaybackEvidenceValidator.canClaim(c, PlaybackEvidenceStage.STREAM_URL_RESOLVED))
        assertFalse(PlaybackEvidenceValidator.canClaim(c, PlaybackEvidenceStage.STREAM_VERIFIED))
    }

    @Test
    fun streamUrlResolvedDoesNotImplyStreamVerifiedOrPlayback() {
        val c = chain(verifiedRecord(PlaybackEvidenceStage.STREAM_URL_RESOLVED))
        assertTrue(PlaybackEvidenceValidator.canClaim(c, PlaybackEvidenceStage.STREAM_URL_RESOLVED))
        assertFalse(PlaybackEvidenceValidator.canClaim(c, PlaybackEvidenceStage.STREAM_VERIFIED))
        assertFalse(PlaybackEvidenceValidator.canClaim(c, PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED))
    }

    @Test
    fun streamVerifiedAndDecodeVerifiedDoNotImplyPlayerPlayback() {
        val streamOnly = chain(verifiedRecord(PlaybackEvidenceStage.STREAM_VERIFIED))
        assertFalse(PlaybackEvidenceValidator.canClaim(streamOnly, PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED))
        assertFalse(PlaybackEvidenceValidator.canClaim(streamOnly, PlaybackEvidenceStage.DECODE_VERIFIED))

        val decodeOnly = chain(
            verifiedRecord(PlaybackEvidenceStage.STREAM_VERIFIED),
            verifiedRecord(PlaybackEvidenceStage.DECODE_VERIFIED),
        )
        assertTrue(PlaybackEvidenceValidator.canClaim(decodeOnly, PlaybackEvidenceStage.DECODE_VERIFIED))
        assertFalse(PlaybackEvidenceValidator.canClaim(decodeOnly, PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED))
        assertFalse(PlaybackEvidenceValidator.canClaim(decodeOnly, PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED))
    }

    @Test
    fun playerPlaybackRequiresContinuousEvidenceAndNeverImpliesDeviceOutput() {
        val withoutContinuousFlag = chain(
            verifiedRecord(PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED),
        )
        assertFalse(PlaybackEvidenceValidator.canClaim(withoutContinuousFlag, PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED))

        val playerRecord = verifiedRecord(PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED)
            .copy(playerContinuousPlayback = true, description = "ExoPlayer 持续播放 30s，进度前进无中断")
        val playerOnly = chain(playerRecord)
        assertTrue(PlaybackEvidenceValidator.canClaim(playerOnly, PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED))
        assertFalse(PlaybackEvidenceValidator.canClaim(playerOnly, PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED))

        // 即便伪造一条 DEVICE_OUTPUT_VERIFIED 记录，但缺少真实设备输出标志，也必须拒绝升级。
        val fakeDeviceRecord = verifiedRecord(PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED)
            .copy(deviceOutputConfirmed = false, description = "播放器回调报 playing，未测设备输出")
        val rejectedUpgrade = PlaybackEvidenceValidator.validateClaim(
            chain(playerRecord, fakeDeviceRecord),
            PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED,
        )
        assertFalse(rejectedUpgrade.valid)
        assertTrue(rejectedUpgrade.reasons.any { it.contains("设备输出") })

        val realDeviceRecord = verifiedRecord(PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED)
            .copy(deviceOutputConfirmed = true, description = "AudioTrack getPlaybackHeadPosition 增长且耳机路由电平实测非零")
        assertTrue(
            PlaybackEvidenceValidator.canClaim(chain(playerRecord, realDeviceRecord), PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED),
        )
    }

    @Test
    fun losslessFormatOnlyOrProviderLabelNeverUpgradesToLosslessVerified() {
        val flacFormatOnly = chain(
            verifiedRecord(PlaybackEvidenceStage.LOSSLESS_FORMAT_ONLY)
                .copy(description = "容器/编码为 FLAC，看似无损"),
        )
        assertTrue(PlaybackEvidenceValidator.canClaim(flacFormatOnly, PlaybackEvidenceStage.LOSSLESS_FORMAT_ONLY))
        assertFalse(PlaybackEvidenceValidator.canClaim(flacFormatOnly, PlaybackEvidenceStage.LOSSLESS_VERIFIED))

        val labelOnlyLossless = chain(
            verifiedRecord(PlaybackEvidenceStage.LOSSLESS_VERIFIED)
                .copy(description = "Provider 标签 SQ/FLAC", technicalEvidence = "FLAC"),
        )
        assertFalse(PlaybackEvidenceValidator.canClaim(labelOnlyLossless, PlaybackEvidenceStage.LOSSLESS_VERIFIED))

        val realTechEvidence = verifiedRecord(PlaybackEvidenceStage.LOSSLESS_VERIFIED)
            .copy(
                description = "ffprobe 媒体参数复核",
                technicalEvidence = "PCM s32le 96000Hz/24bit，频谱高频延伸至 45kHz，非伪无损",
            )
        assertTrue(
            PlaybackEvidenceValidator.canClaim(
                chain(realTechEvidence),
                PlaybackEvidenceStage.LOSSLESS_VERIFIED,
            ),
        )
    }

    @Test
    fun unverifiedOrReferenceFreeRecordsDoNotCountAndVerifiedStagesReflectOnlyProvenStages() {
        val unverifiedUrl = verifiedRecord(PlaybackEvidenceStage.STREAM_URL_RESOLVED).copy(verified = false)
        val noReference = verifiedRecord(PlaybackEvidenceStage.SEARCH_MATCHED).copy(
            evidenceHash = null,
            evidenceUrl = null,
        )
        val streamVerified = verifiedRecord(PlaybackEvidenceStage.STREAM_VERIFIED)
        val c = chain(unverifiedUrl, noReference, streamVerified)
        assertEquals(setOf(PlaybackEvidenceStage.STREAM_VERIFIED), PlaybackEvidenceValidator.verifiedStages(c))
    }
}
