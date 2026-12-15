package com.nkudrin713.kradnik.download.platform

import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.UnsupportedUrlException
import com.nkudrin713.kradnik.download.testSourceRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class PlatformResolverTest {
    @Test
    fun rejectsUnknownPlatform() {
        assertFailsWith<UnsupportedPlatformException> {
            testSourceRegistry().resolve("https://example.com/video")
        }
    }

    @Test
    fun youtubeBuildsVideoAndAudioSpecs() {
        val specs = testSourceRegistry().resolve("https://youtube.com/watch?v=id")

        assertEquals(OutputType.VIDEO, specs.primary.outputType)
        assertEquals("youtube_h264_mobile_2gb", specs.primary.source.settings.presetName)
        assertEquals(OutputType.AUDIO, assertNotNull(specs.audio).outputType)
        assertEquals("youtube_audio", specs.audio.source.settings.presetName)
        assertEquals(listOf("--merge-output-format", "mp4"), specs.primary.source.settings.extraArgs)
    }

    @Test
    fun youtubeAliasesPreserveOriginalUrlsAndShareVideoAndAudioIdentities() {
        val urls = listOf(
            "https://www.youtube.com/watch?v=abc&list=PL123",
            "https://m.youtube.com/watch?v=abc&t=42",
            "https://music.youtube.com/watch?v=abc",
            "https://youtu.be/abc?si=tracking",
            "https://youtube.com/shorts/abc",
            "https://youtube.com/live/abc",
            "https://youtube.com/embed/abc",
            "https://youtube.com/v/abc",
        )
        for (url in urls) {
            val specs = testSourceRegistry().resolve(" $url ")
            assertEquals(url, specs.primary.source.ref.originalUrl)
            assertEquals(url, assertNotNull(specs.audio).source.ref.originalUrl)
            assertEquals("https://www.youtube.com/watch?v=abc", specs.primary.source.ref.normalizedUrl)
            assertEquals(specs.primary.source.ref.normalizedUrl, specs.audio.source.ref.normalizedUrl)
            assertEquals("youtube:video:abc:video:youtube_h264_mobile_2gb", specs.primary.cacheKey)
            assertEquals("youtube:video:abc:audio:youtube_audio", specs.audio.cacheKey)
        }
    }

    @Test
    fun recognizesPlatformsBeforeRejectingUnsupportedResourcePaths() {
        val urls = mapOf(
            "https://youtube.com/playlist?list=PL123" to DownloadPlatform.YOUTUBE,
            "https://instagram.com/stories/user/123" to DownloadPlatform.INSTAGRAM,
            "https://vk.com/audio" to DownloadPlatform.VK,
            "https://threads.net/@user" to DownloadPlatform.THREADS,
        )
        val resolver = testSourceRegistry()
        for ((url, platform) in urls) {
            assertEquals(platform, resolver.forUrl(url).platform)
            assertFailsWith<UnsupportedUrlException> { resolver.resolve(url) }
        }
        assertFailsWith<UnsupportedUrlException> { resolver.resolve("ftp://youtube.com/watch?v=abc") }
    }

    @Test
    fun instagramBuildsVideoAndAudioSpecs() {
        val specs = testSourceRegistry().resolve(
            "https://www.instagram.com/reel/abc/?igshid=tracking",
        )

        assertEquals("https://www.instagram.com/reel/abc/", specs.primary.source.ref.normalizedUrl)
        assertEquals(DownloadPlatform.INSTAGRAM, specs.primary.source.ref.platform)
        assertEquals("instagram_mobile_video", specs.primary.source.settings.presetName)
        assertEquals("instagram_audio", assertNotNull(specs.audio).source.settings.presetName)
    }
}
