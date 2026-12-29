package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DownloadSpecTest {
    @Test
    fun snapshotKeepsThePositionsLoadedAtClaimTime() {
        val saved = mutableListOf(PlaylistAudioResult(1, "original"))
        val plan = PlaylistPlan(testSpec().source, "key", listOf(PlaylistAudioEntry(1, "id", "url", "Track", null)))
        val job = DownloadJob(plan, 1, JobRecipient(1, 2), playlistResults = saved)
        saved[0] = saved.single().copy(state = PlaylistItemState.DELIVERED)
        assertEquals(PlaylistItemState.STAGED, job.playlistResults.single().state)
    }

    @Test
    fun createsExecutionRequestFromJobSnapshot() {
        val job = DownloadJob(
            id = 1,
            recipient = JobRecipient(0, 0),
            spec = testSpec().copy(
                source = testSpec().source.copy(
                    ref = testSpec().source.ref.copy(
                        platform = DownloadPlatform.YOUTUBE,
                        originalUrl = "https://example.com/raw",
                        normalizedUrl = "https://example.com/normalized",
                    ),
                    presetName = "preset",
                    extractor = ExtractorSettings(formatSelector = "format", extraArgs = listOf("-x", "--audio-format", "mp3")),
                ),
                cacheKey = "cache-key",
                outputType = OutputType.AUDIO,
            ),
        )
        val actual = assertIs<SinglePlan>(job.spec)

        assertEquals("https://example.com/raw", actual.source.ref.originalUrl)
        assertEquals("https://example.com/normalized", actual.source.ref.normalizedUrl)
        assertEquals("cache-key", actual.cacheKey)
        assertEquals(OutputType.AUDIO, actual.outputType)
        assertEquals(DownloadPlatform.YOUTUBE, actual.source.ref.platform)
        assertEquals("preset", actual.source.presetName)
        assertEquals("format", actual.source.requireExtractor().formatSelector)
        assertEquals(listOf("-x", "--audio-format", "mp3"), actual.source.requireExtractor().extraArgs)
    }
}
