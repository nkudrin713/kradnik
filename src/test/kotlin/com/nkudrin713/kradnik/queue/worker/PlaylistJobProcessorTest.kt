package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.AudioDownloader
import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistItemFailure
import com.nkudrin713.kradnik.download.PlaylistItemState
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.playlist.AudioMessagesPlaylistWorkflow
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.source.testSourceRegistry
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.PlaylistTrack
import com.nkudrin713.kradnik.telegram.sender.DeliveryContext
import com.nkudrin713.kradnik.telegram.sender.TelegramJobProgress
import com.nkudrin713.kradnik.telegram.sender.TelegramPlaylistSender
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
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
    private val jobs = mockk<JobStore> {
        every { find(any()) } returns null
        every { findAudio(any(), any()) } returns emptyMap()
        every { statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { confirmPlaylistBatch(1, any()) } returns true
    }
    private val ytDlp = mockk<YtDlpService>()
    private val audioOptions = listOf("--extractor-args", "youtube:player_client=default")
    private val fileSender = mockk<TelegramPlaylistSender> {
        coEvery { checkStorage() } returns Unit
        every { playlistReceipt(any()) } answers { "playlist:${firstArg<Int>()}" }
    }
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
        every { jobs.findAudio(any(), any()) } returns mapOf("one" to "file-one", "two" to "file-two")
        every { jobs.savePlaylistResult(1, any()) } answers {
            results += secondArg<PlaylistAudioResult>()
            true
        }
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { jobs.complete(job.id, "playlist:2") } returns true
        coEvery { fileSender.sendAudioBatch(any(), any()) } returns listOf("first", "second")

        processor().process(job)

        coVerify {
            fileSender.sendAudioBatch(
                DeliveryContext.Chat(20, 21),
                match { it.map(PlaylistTrack::fileId) == listOf("file-one", "file-two") },
            )
        }
        coVerify(exactly = 0) { ytDlp.download(any(), any(), any()) }
        verify(exactly = 0) { jobs.findById(1) }
        verify { jobs.complete(job.id, "playlist:2") }
        verify { telegram.editFinalMessage(com.nkudrin713.kradnik.telegram.MessageAddress.Chat(20, 22), "✅ Sent 2 of 2") }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun restartSkipsConfirmedPositionsAndCountsAllSuccessfulTracks() = runTest {
        val entries = listOf(2, 7, 12).map { PlaylistAudioEntry(it, "same", "url", "Title", null) }
        val plan = PlaylistPlan(testSpec().source, "key", entries)
        val saved = listOf(
            PlaylistAudioResult(12, "last"),
            PlaylistAudioResult(2, "first", state = PlaylistItemState.DELIVERED),
            PlaylistAudioResult(7, error = "unavailable"),
        )
        val workflow = AudioMessagesPlaylistWorkflow(jobs, AudioDownloader(testSourceRegistry()), fileSender, WorkDirCleaner(root.toString()))
        coEvery { fileSender.sendAudioBatch(any(), any()) } returns listOf("last")
        val result = workflow.run(1, plan, saved, DeliveryContext.Chat(20), root, JobProgress {})
        assertEquals(DeliveryResult.Playlist("playlist:2", 2, listOf(saved.last())), result)
        coVerify(exactly = 1) { fileSender.sendAudioBatch(any(), listOf(PlaylistTrack(12, "last", "Title"))) }
        verify(exactly = 1) { jobs.confirmPlaylistBatch(1, setOf(12)) }
        coVerify(exactly = 0) { fileSender.checkStorage() }
    }

    @Test
    fun uploadFailureOffersOnlyUnconfirmedAndRetryableTracksWithoutReloading() = runTest {
        val entries = (1..14).map { PlaylistAudioEntry(it, "id-$it", "url", "Track $it", null) }
        val job = DownloadJob(
            recipient = JobRecipient(0, 20),
            statusAddress = MessageAddress.Chat(20, 22),
            id = 1,
            spec = PlaylistPlan(testSpec().source, "key", entries),
            playlistResults = (1..11).map { PlaylistAudioResult(it, "file-$it") } + listOf(
                PlaylistAudioResult(12, failure = PlaylistItemFailure.PRIVATE),
                PlaylistAudioResult(13, failure = PlaylistItemFailure.NETWORK),
                PlaylistAudioResult(14, "already-sent", state = PlaylistItemState.DELIVERED),
            ),
        )
        every { jobs.fail(1, "second batch") } returns true
        coEvery { fileSender.sendAudioBatch(any(), any()) } returns List(10) { "sent-$it" } andThenThrows IllegalStateException("second batch")

        processor().process(job)

        verify(exactly = 1) { jobs.confirmPlaylistBatch(1, (1..10).toSet()) }
        verify(exactly = 0) { jobs.findById(any()) }
        verify(exactly = 1) { telegram.editPlaylistReport(MessageAddress.Chat(20, 22), any(), 1, job.recipient.language, 2, false, any()) }
    }

    @Test
    fun rejectedCheckpointStopsBeforeDelivery() = runTest {
        val entry = PlaylistAudioEntry(4, "cached", "url", "Title", null)
        val plan = PlaylistPlan(testSpec().source, "key", listOf(entry))
        every { jobs.findAudio(any(), any()) } returns mapOf("cached" to "file")
        every { jobs.savePlaylistResult(1, any()) } returns false
        val workflow = AudioMessagesPlaylistWorkflow(jobs, AudioDownloader(testSourceRegistry()), fileSender, WorkDirCleaner(root.toString()))

        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> {
            workflow.run(1, plan, emptyList(), DeliveryContext.Chat(20), root, com.nkudrin713.kradnik.download.JobProgress {})
        }
        coVerify(exactly = 0) { fileSender.sendAudioBatch(any(), any()) }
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
        every { jobs.find(any()) } returns null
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
        every { jobs.find(any()) } returns null
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { jobs.complete(job.id, "playlist:1") } returns true
        every { jobs.fail(job.id, any()) } returns true
        val saved = Collections.synchronizedList(mutableListOf<PlaylistAudioResult>())
        every { jobs.savePlaylistResult(1, any()) } answers {
            saved += secondArg<PlaylistAudioResult>()
            true
        }
        coEvery { ytDlp.download(any(), any(), audioOptions) } answers {
            val spec = firstArg<com.nkudrin713.kradnik.source.SourceRequest>()
            if (!hasSuccess || spec.ref.originalUrl.endsWith("two")) {
                throw com.nkudrin713.kradnik.download.DownloadFailure(com.nkudrin713.kradnik.download.DownloadFailureReason.SOURCE_UNAVAILABLE, "Private video", playlistFailure = com.nkudrin713.kradnik.download.PlaylistItemFailure.PRIVATE)
            }
            DownloadedFile(Files.write(secondArg<Path>().resolve("track.mp3"), byteArrayOf(1)), 1)
        }
        coEvery { fileSender.stagePlaylistAudio(any(), any()) } returns "saved"
        coEvery { fileSender.sendAudioBatch(any(), any()) } returns listOf("first")

        processor().process(job)

        if (hasSuccess) {
            verify {
                telegram.editFinalMessage(
                    com.nkudrin713.kradnik.telegram.MessageAddress.Chat(20, 22),
                    match { it.contains("2. <a href=\"https://www.youtube.com/watch?v=two\">Two</a>") && it.contains("private", ignoreCase = true) },
                    html = true,
                )
            }
        } else {
            verify {
                telegram.editPlaylistReport(
                    com.nkudrin713.kradnik.telegram.MessageAddress.Chat(20, 22),
                    match { it.contains("2. <a href=\"https://www.youtube.com/watch?v=two\">Two</a>") && it.contains("private", ignoreCase = true) },
                    1,
                    job.recipient.language,
                    0,
                    false,
                    any(),
                )
            }
        }
        assertEquals(if (hasSuccess) 1 else 2, saved.count { it.fileId == null })
        coVerify(exactly = if (hasSuccess) 1 else 0) { fileSender.sendAudioBatch(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    private fun processor(delivery: AudioMessagesPlaylistWorkflow? = null): JobExecutor {
        val cleaner = WorkDirCleaner(root.toString())
        val progress = TelegramJobProgress(telegram, telegramMessages(), jobs, mockk(relaxed = true))
        val audio = delivery ?: AudioMessagesPlaylistWorkflow(jobs, AudioDownloader(testSourceRegistry(ytDlp)), fileSender, cleaner)
        return JobExecutor(mockk(), PlaylistJobProcessor(audio, mockk()), JobLifecycle(jobs, progress, testSourceRegistry()), cleaner)
    }

    @Test
    fun cancellationBeforeCompletionSuppressesPartialSuccessSummary() = runTest {
        val delivery = mockk<AudioMessagesPlaylistWorkflow>()
        val job = DownloadJob(
            recipient = JobRecipient(0, 20),
            statusAddress = MessageAddress.Chat(20, 22),
            id = 1,
            spec = PlaylistPlan(source = testSpec().source, entries = emptyList(), cacheKey = testSpec().cacheKey),
        )
        coEvery { delivery.run(1, any(), any(), any(), any(), any()) } returns DeliveryResult.Playlist("playlist:1", 1, listOf(PlaylistAudioResult(2, error = "unavailable")))
        every { jobs.complete(job.id, "playlist:1") } returns false
        processor(delivery).process(job)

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
        every { jobs.find(any()) } returns null
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        every { jobs.complete(job.id, "playlist:2") } returns true
        every { jobs.savePlaylistResult(1, any()) } answers {
            assertTrue(Files.exists(root.resolve("1/2/track.mp3")))
            true
        }
        coEvery { ytDlp.download(any(), any(), audioOptions) } answers {
            val spec = firstArg<com.nkudrin713.kradnik.source.SourceRequest>()
            assertEquals(listOf("--audio-quality", "96K"), spec.requireExtractor().extraArgs.drop(3).take(2))
            val path = Files.write(secondArg<Path>().resolve("track.mp3"), byteArrayOf(1))
            DownloadedFile(path, 1)
        }
        coEvery { fileSender.stagePlaylistAudio(any(), any()) } answers {
            assertTrue(firstArg<DownloadedFile>().file.exists())
            "new-file"
        }
        coEvery { fileSender.sendAudioBatch(any(), any()) } answers {
            assertFalse(Files.exists(root.resolve("1/2")))
            listOf("first", "second")
        }

        processor().process(job)

        coVerify(exactly = 1) { ytDlp.download(match { it.ref.originalUrl == "https://youtu.be/two" }, any(), audioOptions) }
        coVerify { fileSender.sendAudioBatch(DeliveryContext.Chat(20), match { it.map(PlaylistTrack::fileId) == listOf("saved-file", "new-file") }) }
        verify { jobs.complete(job.id, "playlist:2") }
        assertFalse(root.resolve("1").exists())
    }
}
