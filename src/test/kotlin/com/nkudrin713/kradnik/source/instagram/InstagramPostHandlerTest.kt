package com.nkudrin713.kradnik.source.instagram

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.nkudrin713.kradnik.download.AudioUploadPlanner
import com.nkudrin713.kradnik.download.DownloadPreflightService
import com.nkudrin713.kradnik.download.DownloadRejectedException
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.MediaArtifact
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PostHandler
import com.nkudrin713.kradnik.download.PostMediaKind
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.download.video.TelegramVideoPreparer
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRegistry
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.source.ytdlp.YtDlpMetadataDto
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class InstagramPostHandlerTest {
    private val source: InstagramSourceAdapter = mockk { every { platform } returns DownloadPlatform.INSTAGRAM }
    private val videos: TelegramVideoPreparer = mockk()
    private val limits = TelegramUploadLimits(1_000)
    private val handler = PostHandler(SourceRegistry(listOf(source)), DownloadPreflightService(AudioUploadPlanner(limits), limits), videos)
    private val sourceRequest = SourceRequest(
        SourceRef(DownloadPlatform.INSTAGRAM, "https://www.instagram.com/p/TEST/", "https://www.instagram.com/p/TEST/"),
        "instagram",
        ExtractorSettings("best"),
    )
    private val request = SinglePlan(sourceRequest, OutputType.POST, "key")
    private val metadata = jacksonObjectMapper().readValue<YtDlpMetadataDto>("{}")
    private val prepared = InstagramPreparedSource(
        InstagramPreparedDownload(
            "TEST",
            metadata = metadata,
            items = listOf(InstagramMedia(PostMediaKind.VIDEO, null), InstagramMedia(PostMediaKind.PHOTO, null), InstagramMedia(PostMediaKind.VIDEO, null)),
        ),
    )

    @Test
    fun preparesEachVideoInItsOwnDirectoryAndPreservesOrder(@TempDir dir: Path) = runTest {
        coEvery { source.prepare(request) } returns prepared
        coEvery { source.downloadPostItem(sourceRequest, prepared, any(), any()) } answers {
            DownloadedFile(arg<Path>(3).resolve("source"), 100)
        }
        coEvery { videos.prepare(any(), any(), 1) } answers { DownloadedFile(arg<Path>(1).resolve("telegram-video.mp4"), 120) }
        val result = handler.produce(request, dir, 1, JobProgress {}) as MediaArtifact.Post
        assertEquals(listOf(PostMediaKind.VIDEO, PostMediaKind.PHOTO, PostMediaKind.VIDEO), result.items.map { it.kind })
        assertEquals(listOf("item-1", "item-2", "item-3"), result.items.map { it.file.parent.fileName.toString() })
        coVerify(exactly = 2) { videos.prepare(any(), any(), 1) }
    }

    @Test
    fun boundsTotalPostSizeAndDoesNotContinueAfterCancellation(@TempDir dir: Path) = runTest {
        coEvery { source.prepare(request) } returns prepared
        coEvery { source.downloadPostItem(any(), any(), any(), any()) } answers { DownloadedFile(arg<Path>(3).resolve("source"), 600) }
        coEvery { videos.prepare(any(), any(), any()) } answers { firstArg() }
        assertFailsWith<DownloadRejectedException> { handler.produce(request, dir, 1, JobProgress {}) }
        coVerify(exactly = 0) { source.downloadPostItem(any(), any(), 2, any()) }
        coEvery { source.downloadPostItem(any(), any(), 0, any()) } throws CancellationException("cancelled")
        assertFailsWith<CancellationException> { handler.produce(request, dir, 1, JobProgress {}) }
    }

    @Test
    fun ytDlpFallbackSelectsOnlyTheRequestedCarouselPosition(@TempDir dir: Path) = runTest {
        val ytDlp = mockk<YtDlpService>()
        val adapter = InstagramSourceAdapter(mockk(), ytDlp)
        val file = DownloadedFile(dir.resolve("video.mp4"), 100)
        coEvery { ytDlp.download(any(), dir) } returns file
        assertEquals(file, adapter.downloadPostItem(sourceRequest, prepared, 2, dir))
        coVerify { ytDlp.download(sourceRequest.copy(extractor = sourceRequest.requireExtractor().copy(extraArgs = listOf("--playlist-items", "3"))), dir) }
    }
}
