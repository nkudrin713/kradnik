package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform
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
                    settings = testSpec().source.settings.copy(presetName = "preset", formatSelector = "format", extraArgs = listOf("-x", "--audio-format", "mp3")),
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
        assertEquals("preset", actual.source.settings.presetName)
        assertEquals("format", actual.source.settings.formatSelector)
        assertEquals(listOf("-x", "--audio-format", "mp3"), actual.source.settings.extraArgs)
    }
}
