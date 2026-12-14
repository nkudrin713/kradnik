package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.DownloadEngine
import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.delivery.PlaylistDeliveryResult
import com.nkudrin713.kradnik.download.delivery.ResultCache
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.playlist.AudioMessagesPlaylistWorkflow
import com.nkudrin713.kradnik.download.playlist.PlaylistEntryDownloader
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.download.telegram.TelegramJobProgress
import com.nkudrin713.kradnik.download.telegram.TelegramPlaylistSender
import com.nkudrin713.kradnik.download.testPlatformResolver
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
import com.nkudrin713.kradnik.ytdlp.YtDlpService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaylistJobProcessorTest {
    @TempDir lateinit var root: Path
    private val cache = mockk<ResultCache> {
        every { find(any()) } returns null
        every { findPlaylistAudio(any(), any()) } returns null
    }
    private val jobs = mockk<JobStore>()
    private val ytDlp = mockk<YtDlpService>()
    private val audioOptions = listOf("--extractor-args", "youtube:player_client=default")
    private val fileSender = mockk<TelegramPlaylistSender> { coEvery { checkStorage() } returns Unit }
    private val telegram = mockk<TelegramSender>(relaxed = true)

    @Test
    fun reusesCachedTracksDeliversThemInOrderAndCleans() = runTest {
        val job = DownloadJob(
            recipient = JobRecipient(10, 20, 21),
            statusAddress = MessageAddress.Chat(20, 22),
            id = 1,
            status = DownloadJobStatus.PROCESSING,
            spec = PlaylistPlan(
                source = testSpec().source,
                entries = listOf(
                    PlaylistAudioEntry(1, "one", "https://youtu.be/one", "One", 60),
                    PlaylistAudioEntry(2, "two", "https://youtu.be/two", "Two", 120),
                ),
                cacheKey = testSpec().cacheKey,
            ),
        )
        val results = Collections.synchronizedList(mutableListOf<PlaylistAudioResult>())
        every { cache.find("youtube:video:one:audio:youtube_audio:audio:96K") } returns "file-one"
        every { cache.find("youtube:video:two:audio:youtube_audio:audio:96K") } returns "file-two"
        every { jobs.savePlaylistResult(1, any()) } answers {
            results += secondArg<PlaylistAudioResult>()
            true
        }
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { jobs.findById(1) } answers { job.apply { playlistResults = results.toList() } }
        every { jobs.complete(job.id, "playlist:2") } returns true
        coEvery { fileSender.sendPlaylistAudios(any(), any(), any()) } returns "playlist:2"

        processor().process(job)

        coVerify {
            fileSender.sendPlaylistAudios(
                DeliveryContext.fromJob(job),
                job.playlistPlan().entries,
                match { it.sortedBy(PlaylistAudioResult::position).map(PlaylistAudioResult::fileId) == listOf("file-one", "file-two") },
            )
        }
        coVerify(exactly = 0) { ytDlp.download(any(), any(), any()) }
        verify { jobs.complete(job.id, "playlist:2") }
        verify { telegram.editFinalMessage(com.nkudrin713.kradnik.download.delivery.MessageAddress.Chat(20, 22), "✅ Sent 2 of 2") }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun inaccessibleStorageStopsBeforeDownloadingAndDoesNotRecordItemFailures() = runTest {
        val job = DownloadJob(
            recipient = JobRecipient(0, 20),
            statusAddress = MessageAddress.Chat(20, 22),
            id = 1,
            spec = PlaylistPlan(
                source = testSpec().source,
                entries = listOf(PlaylistAudioEntry(1, "one", "https://youtu.be/one", "One", 60)),
                cacheKey = testSpec().cacheKey,
            ),
        )
        every { cache.find(any()) } returns null
        every { jobs.fail(job.id, any()) } returns true
        coEvery { fileSender.checkStorage() } throws IllegalStateException("chat not found")

        processor().process(job)

        coVerify(exactly = 0) { ytDlp.download(any(), any(), any()) }
        verify(exactly = 0) { jobs.savePlaylistResult(any(), any()) }
        verify { telegram.editFailure(any(), match { it.contains("storage", ignoreCase = true) }, any(), any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = [true, false])
    fun reportsSourceFailuresForPartialAndEmptyResults(hasSuccess: Boolean) = runTest {
        val job = DownloadJob(
            recipient = JobRecipient(0, 20),
            statusAddress = MessageAddress.Chat(20, 22),
            id = 1,
            spec = PlaylistPlan(
                source = testSpec().source,
                entries = listOf(
                    PlaylistAudioEntry(1, "one", "https://youtu.be/one", "One", 60),
                    PlaylistAudioEntry(2, "two", "https://youtu.be/two", "Two", 60),
                ),
                cacheKey = testSpec().cacheKey,
            ),
        )
        every { cache.find(any()) } returns null
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { jobs.findById(1) } returns job
        every { jobs.complete(job.id, "playlist:1") } returns true
        every { jobs.fail(job.id, any()) } returns true
        every { jobs.savePlaylistResult(1, any()) } answers {
            synchronized(job) { job.playlistResults += secondArg<PlaylistAudioResult>() }
            true
        }
        coEvery { ytDlp.download(any(), any(), audioOptions) } answers {
            val spec = firstArg<com.nkudrin713.kradnik.download.source.SourceRequest>()
            if (!hasSuccess || spec.ref.originalUrl.endsWith("two")) {
                throw com.nkudrin713.kradnik.download.domain.DownloadFailure(com.nkudrin713.kradnik.download.domain.DownloadFailureReason.SOURCE_UNAVAILABLE, "Private video", playlistFailure = com.nkudrin713.kradnik.download.domain.PlaylistItemFailure.PRIVATE)
            }
            DownloadedFile(Files.write(secondArg<Path>().resolve("track.mp3"), byteArrayOf(1)), 1)
        }
        coEvery { fileSender.stagePlaylistAudio(any(), any()) } returns "saved"
        coEvery { fileSender.sendPlaylistAudios(any(), any(), any()) } returns "playlist:1"

        processor().process(job)

        if (hasSuccess) {
            verify {
                telegram.editFinalMessage(
                    com.nkudrin713.kradnik.download.delivery.MessageAddress.Chat(20, 22),
                    match { it.contains("2. <a href=\"https://www.youtube.com/watch?v=two\">Two</a>") && it.contains("private", ignoreCase = true) },
                    html = true,
                )
            }
        } else {
            verify {
                telegram.editPlaylistReport(
                    com.nkudrin713.kradnik.download.delivery.MessageAddress.Chat(20, 22),
                    match { it.contains("2. <a href=\"https://www.youtube.com/watch?v=two\">Two</a>") && it.contains("private", ignoreCase = true) },
                    1,
                    job.recipient.language,
                    0,
                    false,
                    any(),
                )
            }
        }
        assertEquals(if (hasSuccess) 1 else 2, job.playlistResults.count { it.fileId == null })
        coVerify(exactly = if (hasSuccess) 1 else 0) { fileSender.sendPlaylistAudios(any(), any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    private fun processor() = PlaylistJobProcessor(
        telegramDelivery = AudioMessagesPlaylistWorkflow(jobs, PlaylistEntryDownloader(DownloadEngine(testPlatformResolver(ytDlp))), fileSender, cache, WorkDirCleaner(root.toString())),
        zipDelivery = mockk(),
        lifecycle = JobLifecycle(jobs, TelegramJobProgress(telegram, telegramMessages(), jobs, mockk(relaxed = true), DownloadEngine(testPlatformResolver()))),
        progress = TelegramJobProgress(telegram, telegramMessages(), jobs, mockk(relaxed = true), DownloadEngine(testPlatformResolver())),
        workDirCleaner = WorkDirCleaner(root.toString()),
    )

    @Test
    fun cancellationBeforeCompletionSuppressesPartialSuccessSummary() = runTest {
        val delivery = mockk<AudioMessagesPlaylistWorkflow>()
        val job = DownloadJob(
            recipient = JobRecipient(0, 20),
            statusAddress = MessageAddress.Chat(20, 22),
            id = 1,
            spec = PlaylistPlan(source = testSpec().source, entries = emptyList(), cacheKey = testSpec().cacheKey),
        )
        coEvery { delivery.run(1, any(), any(), any(), any(), any()) } returns PlaylistDeliveryResult(1, 1, "playlist:1")
        every { jobs.complete(job.id, "playlist:1") } returns false
        val processor = PlaylistJobProcessor(delivery, mockk(), JobLifecycle(jobs, TelegramJobProgress(telegram, telegramMessages(), jobs, mockk(relaxed = true), DownloadEngine(testPlatformResolver()))), TelegramJobProgress(telegram, telegramMessages(), jobs, mockk(relaxed = true), DownloadEngine(testPlatformResolver())), WorkDirCleaner(root.toString()))

        processor.process(job)

        verify(exactly = 0) { telegram.sendMessage(any(), any()) }
        verify(exactly = 0) { telegram.sendHtmlMessage(any(), any()) }
        verify(exactly = 0) { telegram.deleteMessage(any(), any()) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun resumesAudioResultsAndDeletesNewFilesOnlyAfterStaging() = runTest {
        val job = DownloadJob(
            recipient = JobRecipient(0, 20),
            statusAddress = MessageAddress.Chat(20, 22),
            id = 1,
            status = DownloadJobStatus.PROCESSING,
            playlistResults = listOf(PlaylistAudioResult(1, "saved-file")),
            spec = PlaylistPlan(
                source = testSpec().source,
                entries = listOf(
                    PlaylistAudioEntry(1, "one", "https://youtu.be/one", "One", 60),
                    PlaylistAudioEntry(2, "two", "https://youtu.be/two", "Two", 60),
                ),
                cacheKey = testSpec().cacheKey,
            ),
        )
        every { cache.find(any()) } returns null
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { jobs.findById(1) } returns job
        every { jobs.complete(job.id, "playlist:2") } returns true
        every { jobs.savePlaylistResult(1, any()) } answers {
            assertTrue(Files.exists(root.resolve("1/2/track.mp3")))
            job.playlistResults += secondArg<PlaylistAudioResult>()
            true
        }
        coEvery { ytDlp.download(any(), any(), audioOptions) } answers {
            val spec = firstArg<com.nkudrin713.kradnik.download.source.SourceRequest>()
            assertEquals(listOf("--audio-quality", "96K"), spec.settings.extraArgs.drop(3).take(2))
            val path = Files.write(secondArg<Path>().resolve("track.mp3"), byteArrayOf(1))
            DownloadedFile(path, 1)
        }
        coEvery { fileSender.stagePlaylistAudio(any(), any()) } answers {
            assertTrue(firstArg<DownloadedFile>().file.exists())
            "new-file"
        }
        coEvery { fileSender.sendPlaylistAudios(any(), any(), any()) } answers {
            assertFalse(Files.exists(root.resolve("1/2")))
            "playlist:2"
        }

        processor().process(job)

        coVerify(exactly = 1) { ytDlp.download(match { it.ref.originalUrl == "https://youtu.be/two" }, any(), audioOptions) }
        coVerify { fileSender.sendPlaylistAudios(DeliveryContext.fromJob(job), job.playlistPlan().entries, match { it.map(PlaylistAudioResult::fileId) == listOf("saved-file", "new-file") }) }
        verify { jobs.complete(job.id, "playlist:2") }
        assertFalse(root.resolve("1").exists())
    }
}
