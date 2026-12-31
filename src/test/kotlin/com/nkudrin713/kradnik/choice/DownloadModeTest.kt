package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.testSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownloadModeTest {
    private val original = DownloadChoiceOptionSnapshot("video_original", "Source", null, false, true, null, testSpec(), height = 2160)
    private val hd = original.copy(key = "video_720", height = 720)
    private val audio = original.copy(key = "audio", spec = testSpec().copy(outputType = OutputType.AUDIO), height = null)

    @Test
    fun capsQualityAndSkipsOversizedVideosWithoutChangingMediaType() {
        val options = listOf(audio, hd.copy(key = "video_480", height = 480), original, hd, hd.copy(key = "video_1080", height = 1080, available = false))
        assertEquals(original, DownloadMode.BEST_VIDEO.resolve(options))
        assertEquals(hd, DownloadMode.VIDEO_1080.resolve(options))
        assertEquals(hd, DownloadMode.VIDEO_720.resolve(options))
        assertNull(DownloadMode.VIDEO_360.resolve(options))
        assertEquals(audio, DownloadMode.AUDIO.resolve(options))
        assertNull(DownloadMode.POST.resolve(options))
        assertNull(DownloadMode.COVER.resolve(options))
        assertNull(DownloadMode.ASK.resolve(options))
        assertNull(DownloadMode.AUDIO.resolve(listOf(audio.copy(available = false), hd)))
    }

    @Test
    fun respectsActualOriginalHeightAndUnknownResolution() {
        val unusual = original.copy(height = 900)
        assertEquals(unusual, DownloadMode.VIDEO_1080.resolve(listOf(unusual, hd)))
        assertEquals(hd, DownloadMode.VIDEO_720.resolve(listOf(unusual, hd)))
        val unknown = original.copy(height = null)
        assertNull(DownloadMode.VIDEO_1080.resolve(listOf(unknown)))
        assertEquals(unknown, DownloadMode.BEST_VIDEO.resolve(listOf(unknown)))
    }
}
