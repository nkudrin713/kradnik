package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadSpecTest {
    @Test
    fun createsExecutionRequestFromJobSnapshot() {
        val actual = DownloadJob(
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
        ).singlePlan()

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
