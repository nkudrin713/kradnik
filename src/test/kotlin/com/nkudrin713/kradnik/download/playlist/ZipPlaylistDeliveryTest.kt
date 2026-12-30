package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.AudioDownloader
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.PlaylistWorkspaceBudget
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobClaim
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.queue.worker.JobExecutor
import com.nkudrin713.kradnik.queue.worker.JobLifecycle
import com.nkudrin713.kradnik.queue.worker.PlaylistJobProcessor
import com.nkudrin713.kradnik.source.testSourceRegistry
import com.nkudrin713.kradnik.source.ytdlp.YtDlpException
import com.nkudrin713.kradnik.source.ytdlp.YtDlpFileSizeLimitException
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.nkudrin713.kradnik.telegram.sender.TelegramInput
import com.nkudrin713.kradnik.telegram.sender.TelegramJobProgress
import com.nkudrin713.kradnik.telegram.sender.TelegramMediaSender
import com.nkudrin713.kradnik.telegram.sender.TelegramPlaylistSender
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ZipPlaylistDeliveryTest {
    @TempDir lateinit var root: Path
    private val jobs = mockk<JobStore>(relaxed = true)
    private val downloader = mockk<AudioDownloader>()
    private val sender = mockk<TelegramMediaSender>()
    private val telegram = mockk<TelegramSender>(relaxed = true)
    private val job = job()

    private fun job(results: List<PlaylistAudioResult> = emptyList()) = DownloadJob(
        playlistResults = results,
        recipient = JobRecipient(0, 20, 21),
        statusAddress = MessageAddress.Chat(20, 22),
        id = 1,
        status = DownloadJobStatus.PROCESSING,
        spec = PlaylistPlan(
            source = testSpec().source,
            deliveryMode = PlaylistDeliveryMode.ZIP,
            title = "Плейлист",
            entries = (1..3).map { PlaylistAudioEntry(it, "video-$it", "https://youtu.be/video-$it", "Track $it", 60) },
            cacheKey = testSpec().cacheKey,
        ),
    )

    @Test
    fun sendsPartialArchiveWithActualCountAndRebuildsPreviouslyPersistedItems() = runBlocking {
        val job = job(listOf(PlaylistAudioResult(1, "old-file-id"), PlaylistAudioResult(2, error = "previous error")))
        successfulDownloads()
        coEvery { downloader.download(match { it.position == 2 }, any(), job.spec.source) } throws YtDlpException("Unavailable")
        coEvery { sender.sendDocument(20, any(), 21) } answers {
            val path = secondArg<TelegramInput.Local>().path
            assertEquals("2 – Плейлист.zip", path.fileName.toString())
            ZipFile(path.toFile()).use { zip ->
                assertEquals(listOf("001 – Track 1.mp3", "003 – Track 3.mp3"), zip.entries().toList().map { it.name })
            }
            "zip-file-id"
        }

        processor().process(job)

        coVerify(exactly = 3) { downloader.download(any(), any(), job.spec.source) }
        verify { jobs.complete(job.claim, "zip-file-id") }
        verify(exactly = 0) { jobs.savePlaylistResult(any(), any()) }
        verify { jobs.savePlaylistFailures(JobClaim(1, null), match { it.map(PlaylistAudioResult::position) == listOf(2) }) }
        verify { telegram.editPlaylistProgress(any(), "📦 Creating ZIP archive", 1, job.recipient.language, any()) }
        verify {
            telegram.editPlaylistReport(
                MessageAddress.Chat(20, 22),
                match { "2. <a href=" in it && "Track 2" in it && "Recording unavailable" in it },
                1,
                job.recipient.language,
                1,
                true,
            )
        }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun rejectsActualTotalSizeAndCleansWithoutUploading() = runBlocking {
        successfulDownloads(100)
        processor(limit = 250).process(job)
        verify { jobs.fail(job.claim, any()) }
        verify { telegram.editFailure(any(), telegramMessages().text(job.recipient.language, MessageKey.ERROR_PLAYLIST_ZIP_TOO_LARGE), any(), job.recipient.language, job.id) }
        coVerify(exactly = 0) { sender.sendDocument(any(), any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun rejectsYtDlpWorkspaceOverflowInsteadOfSendingPartialArchive() = runBlocking {
        successfulDownloads()
        coEvery { downloader.download(match { it.position == 2 }, any(), job.spec.source) } throws YtDlpFileSizeLimitException()
        processor().process(job)
        verify { telegram.editFailure(any(), telegramMessages().text(job.recipient.language, MessageKey.ERROR_PLAYLIST_ZIP_TOO_LARGE), any(), job.recipient.language, job.id) }
        coVerify(exactly = 0) { sender.sendDocument(any(), any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun diskFailureAbortsWholeJob() = runBlocking {
        successfulDownloads()
        coEvery { downloader.download(match { it.position == 2 }, any(), job.spec.source) } throws IOException("Disk failure")
        processor().process(job)
        verify { jobs.fail(job.claim, "Disk failure") }
        coVerify(exactly = 0) { sender.sendDocument(any(), any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun allUnavailableItemsFailWithoutEmptyArchive() = runBlocking {
        successfulDownloads()
        coEvery { downloader.download(any(), any(), job.spec.source) } throws YtDlpException("Unavailable")
        processor().process(job)
        verify { jobs.fail(job.claim, "No playlist items could be downloaded") }
        verify { jobs.savePlaylistFailures(JobClaim(1, null), match { it.size == 3 }) }
        coVerify(exactly = 0) { sender.sendDocument(any(), any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun uploadFailureCleansAndDoesNotCompleteJob() = runBlocking {
        successfulDownloads()
        coEvery { sender.sendDocument(any(), any(), any()) } throws IOException("Upload failed")
        processor().process(job)
        verify { jobs.fail(job.claim, "Upload failed") }
        verify(exactly = 0) { jobs.complete(any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun cancellationDuringPackingCleansFilesAndDoesNotUpload() = runBlocking {
        successfulDownloads()
        val builder = mockk<PlaylistZipBuilder>()
        val packing = CompletableDeferred<Unit>()
        coEvery { builder.build(any(), any(), any(), any()) } coAnswers {
            packing.complete(Unit)
            awaitCancellation()
        }
        val processing = launch { processor(builder = builder).process(job) }
        packing.await()
        every { jobs.statusOf(1) } returns DownloadJobStatus.CANCELLED_BY_USER
        processing.cancelAndJoin()
        coVerify(exactly = 0) { sender.sendDocument(any(), any(), any()) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun timeLimitFailsJobInsteadOfLeavingItProcessing() = runBlocking {
        successfulDownloads()
        coEvery { downloader.download(any(), any(), job.spec.source) } coAnswers { awaitCancellation() }
        processor(timeout = Duration.ofMillis(100)).process(job)
        verify { jobs.fail(job.claim, "Playlist archive exceeded its time limit") }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun monitorsTemporaryFilesWhileDownloaderIsStillRunning() = runBlocking {
        successfulDownloads()
        coEvery { downloader.download(any(), any(), job.spec.source) } coAnswers {
            Files.write(secondArg<Path>().resolve("incomplete.part"), ByteArray(40_000))
            awaitCancellation()
        }
        processor(limit = 10_000).process(job)
        verify { telegram.editFailure(any(), telegramMessages().text(job.recipient.language, MessageKey.ERROR_PLAYLIST_ZIP_TOO_LARGE), any(), job.recipient.language, job.id) }
        coVerify(exactly = 0) { sender.sendDocument(any(), any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    @Test
    fun cancellationDuringDownloadCleansWithoutFailingOrCompleting() = runBlocking {
        successfulDownloads()
        val downloading = CompletableDeferred<Unit>()
        coEvery { downloader.download(any(), any(), job.spec.source) } coAnswers {
            Files.write(secondArg<Path>().resolve("incomplete.part"), byteArrayOf(1))
            downloading.complete(Unit)
            awaitCancellation()
        }
        val processing = launch { processor().process(job) }
        downloading.await()
        every { jobs.statusOf(1) } returns DownloadJobStatus.CANCELLED_BY_USER
        processing.cancelAndJoin()
        verify(exactly = 0) { jobs.fail(any(), any()) }
        verify(exactly = 0) { jobs.complete(any(), any()) }
        assertFalse(Files.exists(root.resolve("1")))
    }

    private fun successfulDownloads(size: Int = 10) {
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { jobs.savePlaylistFailures(JobClaim(1, null), any()) } returns true
        every { jobs.complete(any(), any()) } returns true
        every { jobs.fail(any(), any()) } returns true
        coEvery { downloader.download(any(), any(), job.spec.source) } answers {
            val path = Files.write(secondArg<Path>().resolve("track.mp3"), ByteArray(size))
            DownloadedFile(path, size.toLong())
        }
    }

    private fun processor(limit: Long = 10_000, builder: PlaylistZipBuilder = PlaylistZipBuilder(), timeout: Duration = Duration.ofHours(2)): JobExecutor {
        val cleaner = WorkDirCleaner(root.toString())
        val progress = TelegramJobProgress(telegram, telegramMessages(), jobs, mockk(relaxed = true))
        val zip = ZipPlaylistWorkflow(jobs, downloader, builder, TelegramPlaylistSender(sender, TelegramBotProperties(token = "test")), TelegramUploadLimits(limit), cleaner, PlaylistWorkspaceBudget(TelegramUploadLimits(limit)), timeout = timeout)
        return JobExecutor(mockk(), PlaylistJobProcessor(mockk(), zip), JobLifecycle(jobs, progress, testSourceRegistry()), cleaner)
    }
}
