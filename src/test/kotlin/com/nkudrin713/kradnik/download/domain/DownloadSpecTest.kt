package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadSpecTest {
    @Test
    fun createsExecutionRequestFromJobSnapshot() {
        val actual = DownloadJob(
            spec = testSpec().copy(
                source = testSpec().source.copy(
                    originalUrl = "https://example.com/raw",
                    normalizedUrl = "https://example.com/normalized",
                    platform = DownloadPlatform.YOUTUBE,
                    formatSelector = "format",
                    extraArgs = listOf("-x", "--audio-format", "mp3"),
                    presetName = "preset",
                ),
                cacheKey = "cache-key",
                outputType = OutputType.AUDIO,
            ),
        ).singlePlan()

        assertEquals("https://example.com/raw", actual.source.originalUrl)
        assertEquals("https://example.com/normalized", actual.source.normalizedUrl)
        assertEquals("cache-key", actual.cacheKey)
        assertEquals(OutputType.AUDIO, actual.outputType)
        assertEquals(DownloadPlatform.YOUTUBE, actual.source.platform)
        assertEquals("preset", actual.source.presetName)
        assertEquals("format", actual.source.formatSelector)
        assertEquals(listOf("-x", "--audio-format", "mp3"), actual.source.extraArgs)
    }
}
