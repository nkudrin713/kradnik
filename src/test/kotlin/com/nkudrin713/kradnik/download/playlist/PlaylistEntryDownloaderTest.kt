package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.download.testSourceRegistry
import com.nkudrin713.kradnik.ytdlp.YtDlpPresets
import com.nkudrin713.kradnik.ytdlp.YtDlpService
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PlaylistEntryDownloaderTest {
    @TempDir lateinit var root: Path
    private val ytDlp = mockk<YtDlpService>()
    private val downloader = PlaylistEntryDownloader(testSourceRegistry(ytDlp), TelegramUploadLimits(100))
    private val entry = PlaylistAudioEntry(1, "video", "https://youtu.be/video", "Recording", null)
    private val audioOptions = listOf("--extractor-args", "youtube:player_client=default")
    private val source = SourceRequest(
        SourceRef(DownloadPlatform.YOUTUBE, "playlist", "playlist"),
        "youtube_playlist_audio_320",
        ExtractorSettings("bestaudio", YtDlpPresets.playlistAudioArgs("320K")),
    )

    private val legacy = source.copy(extractor = null)

    @Test
    fun usesSavedSelectionAndSeparatesNewCacheFromLegacyAudio() = runTest {
        coEvery { ytDlp.download(any(), root, audioOptions) } answers {
            val actual = firstArg<SourceRequest>()
            val expected = source.copy(
                ref = source.ref.copy(originalUrl = entry.url, normalizedUrl = "https://www.youtube.com/watch?v=video"),
                extractor = source.requireExtractor().copy(formatSelector = YtDlpPresets.AUDIO_FORMAT_WITH_VIDEO_FALLBACK),
            )
            assertEquals(expected, actual)
            DownloadedFile(Files.write(root.resolve("track.mp3"), ByteArray(20)), 20)
        }
        downloader.download(entry, root, source)
        assertEquals("youtube:video:video:audio:youtube_audio:audio:96K", downloader.cacheKey(entry, legacy))
        assertNotEquals(downloader.cacheKey(entry, legacy), downloader.cacheKey(entry, source))
        assertEquals("youtube:video:video:audio:youtube_audio:audio:320K", downloader.cacheKey(entry, source))
        assertEquals(null, downloader.cacheKey(entry, source.copy(extractor = source.requireExtractor().copy(formatSelector = "custom"))))
        assertEquals(null, downloader.cacheKey(entry, source.copy(extractor = ExtractorSettings("ba", listOf("--audio-quality", "320K")))))
    }

    @ParameterizedTest
    @ValueSource(strings = ["ba/bestaudio", "ba", "bestaudio"])
    fun fallsBackToCombinedAudioWithoutChangingSavedEncoding(selector: String) = runTest {
        val saved = source.copy(extractor = source.requireExtractor().copy(formatSelector = selector))
        coEvery { ytDlp.download(any(), root, audioOptions) } answers {
            val actual = firstArg<SourceRequest>()
            assertEquals("ba/bestaudio/best", actual.requireExtractor().formatSelector)
            assertEquals(saved.requireExtractor().extraArgs, actual.requireExtractor().extraArgs)
            DownloadedFile(Files.write(root.resolve("track.mp3"), ByteArray(20)), 20)
        }
        downloader.download(entry, root, saved)
        assertEquals(selector, saved.requireExtractor().formatSelector)
    }

    @Test
    fun alsoUsesFallbackForLegacyRequestsWithoutSavedEncoding() = runTest {
        coEvery { ytDlp.download(any(), root, audioOptions) } answers {
            val actual = firstArg<SourceRequest>()
            assertEquals("ba/bestaudio/best", actual.requireExtractor().formatSelector)
            assertEquals(YtDlpPresets.playlistAudioArgs("96K"), actual.requireExtractor().extraArgs)
            DownloadedFile(Files.write(root.resolve("track.mp3"), ByteArray(20)), 20)
        }
        downloader.download(entry, root, legacy)
        val blank = source.copy(extractor = source.requireExtractor().copy(formatSelector = " "))
        assertEquals(downloader.cacheKey(entry, legacy), downloader.cacheKey(entry, blank))
        downloader.download(entry, root, blank)
    }

    @Test
    fun preservesExplicitFormatSelection() = runTest {
        coEvery { ytDlp.download(any(), root, audioOptions) } answers {
            assertEquals("140", firstArg<SourceRequest>().requireExtractor().formatSelector)
            DownloadedFile(Files.write(root.resolve("track.mp3"), ByteArray(20)), 20)
        }
        downloader.download(entry, root, source.copy(extractor = source.requireExtractor().copy(formatSelector = "140")))
    }

    @Test
    fun rejectsActualOutputEvenIfReportedSizeIsWrong() = runTest {
        coEvery { ytDlp.download(any(), root, audioOptions) } answers {
            DownloadedFile(Files.write(root.resolve("track.mp3"), ByteArray(101)), 1)
        }
        assertFailsWith<DownloadRejectedException> { downloader.download(entry, root, source) }
    }

    @Test
    fun stopsAnUnknownSizeDownloadWhileItIsStillRunning() = runTest {
        var cancelled = false
        coEvery { ytDlp.download(any(), root, audioOptions) } coAnswers {
            Files.write(root.resolve("source.webm.part"), ByteArray(101))
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        assertFailsWith<DownloadRejectedException> { downloader.download(entry, root, source) }
        assertTrue(cancelled)
    }
}
