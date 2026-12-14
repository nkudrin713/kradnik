package com.nkudrin713.kradnik.ytdlp

import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.DownloadSettings
import com.nkudrin713.kradnik.download.source.MediaSelection
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import kotlin.test.Test
import kotlin.test.assertEquals

class YtDlpSelectionsTest {
    @Test
    fun preservesSavedSettingsAndCacheIdentitiesForOriginalPostsAndCollections() {
        for (platform in DownloadPlatform.entries) {
            val original = spec(listOf("--saved-option", "value"))
            val base = original.copy(source = original.source.copy(ref = original.source.ref.copy(platform = platform)), outputType = OutputType.VIDEO)
            val prefix = platform.dbValue
            val examples = mapOf(
                MediaSelection.OriginalVideo to base.copy(source = base.source.copy(settings = base.source.settings.copy(presetName = "${prefix}_video_original"))),
                MediaSelection.Post("Post text") to base.copy(outputType = OutputType.POST, source = base.source.copy(settings = base.source.settings.copy(presetName = "${prefix}_post")), postText = "Post text"),
                MediaSelection.VideoCollection to base.copy(outputType = OutputType.POST, source = base.source.copy(settings = base.source.settings.copy(presetName = "${prefix}_videos"))),
            )
            for ((selection, expected) in examples) {
                assertEquals(expected, YtDlpSelections.select(base, selection), "$platform: $selection")
            }
        }
    }

    @Test
    fun addsAudioQuality() {
        val actual = spec(
            extraArgs = listOf("-x", "--audio-format", "mp3"),
        ).let { YtDlpSelections.select(it, MediaSelection.Audio("40K")) }

        assertEquals(listOf("-x", "--audio-format", "mp3", "--audio-quality", "40K"), actual.source.settings.extraArgs)
    }

    @Test
    fun replacesAudioQuality() {
        val actual = spec(
            extraArgs = listOf("-x", "--audio-format", "mp3", "--audio-quality", "96K"),
        ).let { YtDlpSelections.select(it, MediaSelection.Audio("40K")) }

        assertEquals(listOf("-x", "--audio-format", "mp3", "--audio-quality", "40K"), actual.source.settings.extraArgs)
    }

    private fun spec(extraArgs: List<String>): SinglePlan {
        return SinglePlan(
            source = SourceRequest(
                SourceRef(DownloadPlatform.YOUTUBE, "https://example.com/raw", "https://example.com/normalized"),
                DownloadSettings("preset", "format", extraArgs),
            ),
            cacheKey = "cache-key",
            outputType = OutputType.AUDIO,
        )
    }
}
