package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.audio.AudioDownloader
import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.delivery.ResultCache
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.MediaArtifact
import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.limit.AudioUploadPlanner
import com.nkudrin713.kradnik.download.limit.DownloadPreflightDecision
import com.nkudrin713.kradnik.download.limit.DownloadPreflightService
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.download.single.SingleMediaDownloader
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.MediaSelection
import com.nkudrin713.kradnik.download.telegram.TelegramFileSender
import com.nkudrin713.kradnik.download.telegram.TelegramJobProgress
import com.nkudrin713.kradnik.download.testSourceRegistry
import com.nkudrin713.kradnik.download.video.TelegramVideoPreparer
import com.nkudrin713.kradnik.telegram.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.TelegramSendException
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
import com.nkudrin713.kradnik.ytdlp.YtDlpPreparedSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.dao.TransientDataAccessResourceException
import java.math.BigDecimal
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class DownloadJobProcessorTest {
    @TempDir lateinit var root: Path
    private val cache = mockk<ResultCache>()
    private val jobs = mockk<JobStore>(relaxed = true)
    private val preflight = spyk(DownloadPreflightService(AudioUploadPlanner(TelegramUploadLimits(100)), TelegramUploadLimits(100)))
    private val video = mockk<TelegramVideoPreparer>()
    private val sender = mockk<TelegramFileSender>()
    private val engine = mockk<SourceRegistry>()
    private val telegram = mockk<TelegramSender>(relaxed = true)
    private fun job(selection: SinglePlan) = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 3), id = 1, spec = selection)

    private val audioSelection = testSpec().copy(outputType = OutputType.AUDIO)
    private val job = job(audioSelection)
    private val spec = assertIs<SinglePlan>(job.spec)
    private val prepared = YtDlpPreparedSource(mockk<MediaMetadata>(relaxed = true))

    private fun processor(preflightService: DownloadPreflightService = preflight): JobExecutor {
        val progress = TelegramJobProgress(telegram, telegramMessages(), jobs, mockk(relaxed = true))
        val media = SingleMediaDownloader(engine, preflightService, AudioDownloader(engine, TelegramUploadLimits(100)), video, mockk(), mockk())
        return JobExecutor(
            DownloadJobProcessor(media, cache, sender, testSourceRegistry(), telegramMessages()),
            mockk(),
            JobLifecycle(jobs, progress, testSourceRegistry()),
            WorkDirCleaner(root.toString()),
        )
    }

    @BeforeEach
    fun setup() {
        every { jobs.complete(any(), any()) } returns true
        every { jobs.fail(any(), any()) } returns true
        every { jobs.statusOf(any()) } returns DownloadJobStatus.PROCESSING
        every { cache.find(any()) } returns null
        coEvery { engine.prepare(spec) } returns prepared
        every { preflight.check(spec, prepared.metadata) } returns DownloadPreflightDecision.Allowed(spec)
        coEvery { engine.download(spec, prepared, any()) } answers {
            val file = arg<Path>(2).resolve("audio.mp3")
            file.writeText("audio")
            DownloadedFile(file, 5)
        }
        coEvery { sender.send(any(), any()) } returns "file"
    }

    @Test
    fun sendsOnceAndRetriesCompletionAfterDatabaseOutage() = runTest {
        every { jobs.complete(job.id, "file") } throws TransientDataAccessResourceException("database offline") andThen true
        processor().process(job)
        coVerify(exactly = 1) { sender.send(any(), any()) }
        verify(exactly = 2) { jobs.complete(job.id, "file") }
        verify { telegram.deleteMessage(2, 3) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun downloaderFailureMarksFailedAndCleans() = runTest {
        coEvery { engine.download(any(), any(), any()) } throws IllegalStateException("download failed")
        processor().process(job)
        verify { jobs.fail(job.id, "download failed") }
        coVerify(exactly = 0) { sender.send(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun telegramFailureMarksFailedWithoutRetry() = runTest {
        coEvery { sender.send(any(), any()) } throws IllegalStateException("Telegram unavailable")
        processor().process(job)
        verify { jobs.fail(job.id, "Telegram unavailable") }
        coVerify(exactly = 1) { sender.send(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun rejectsOversizeFileBeforeSending() = runTest {
        coEvery { engine.download(any(), any(), any()) } returns DownloadedFile(root.resolve("large"), 101)
        processor().process(job)
        verify { jobs.fail(job.id, any()) }
        verify { telegram.editFailure(com.nkudrin713.kradnik.download.delivery.MessageAddress.Chat(2, 3), telegramMessages().text(job.recipient.language, TelegramDownloadStatus.REJECTED_TOO_LARGE.message), any(), job.recipient.language, 1) }
        coVerify(exactly = 0) { sender.send(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun rejectsKnownOversizeBeforeDownload() = runTest {
        every { preflight.check(any(), any()) } returns DownloadPreflightDecision.Rejected("too large")
        processor().process(job)
        verify { jobs.fail(job.id, "too large") }
        coVerify(exactly = 0) { engine.download(any(), any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun prolongedDatabaseOutageReplaysOnlyCompletionAfterCleanup() = runTest {
        val outage = TransientDataAccessResourceException("offline")
        var writes = 0
        var polls = 0
        every { jobs.complete(job.id, "file") } answers {
            if (++writes <= 3) throw outage
            true
        }
        every { jobs.statusOf(job.id) } answers {
            if (writes > 0) {
                assertFalse(root.resolve("1").exists())
                if (++polls <= 2) throw outage
            }
            DownloadJobStatus.PROCESSING
        }

        processor().process(job)

        assertEquals(4, writes)
        coVerify(exactly = 1) { sender.send(any(), any()) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        verify(exactly = 1) { telegram.deleteMessage(2, 3) }
    }

    @Test
    fun recoveryDiscardsTheReceiptIfCancellationWon() = runTest {
        every { jobs.complete(job.id, "file") } throws TransientDataAccessResourceException("offline")
        every { jobs.statusOf(job.id) } returns DownloadJobStatus.PROCESSING andThen DownloadJobStatus.CANCELLED_BY_USER

        processor().process(job)

        coVerify(exactly = 1) { sender.send(any(), any()) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        verify(exactly = 0) { telegram.deleteMessage(any(), any()) }
    }

    @Test
    fun shutdownCancelsRecoveryWithoutFailingOrResending() = runTest {
        every { jobs.complete(job.id, "file") } throws TransientDataAccessResourceException("offline")
        val execution = launch { processor().process(job) }
        kotlinx.coroutines.delay(4_000)
        execution.cancelAndJoin()

        coVerify(exactly = 1) { sender.send(any(), any()) }
        verify(exactly = 1) { jobs.statusOf(job.id) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun recordsOriginalFailureWhenTheDatabaseReturns() = runTest {
        coEvery { engine.download(any(), any(), any()) } throws IllegalStateException("source failed")
        var attempts = 0
        every { jobs.fail(job.id, "source failed") } answers {
            if (++attempts <= 3) throw TransientDataAccessResourceException("offline")
            true
        }
        processor().process(job)
        assertEquals(4, attempts)
        coVerify(exactly = 1) { engine.download(any(), any(), any()) }
        coVerify(exactly = 0) { sender.send(any(), any()) }
    }

    @Test
    fun rejectedFailureDetailsDoNotReplayDelivery() = runTest {
        every { jobs.complete(job.id, "file") } throws IllegalStateException("write failed")
        every { jobs.fail(job.id, "write failed") } throws org.springframework.dao.DataIntegrityViolationException("invalid diagnostic")
        processor().process(job)
        verify(exactly = 1) { jobs.fail(job.id, "Failure details unavailable") }
        coVerify(exactly = 1) { sender.send(any(), any()) }
        verify(exactly = 1) { telegram.editFailure(any(), any(), any(), any(), job.id) }
    }

    @Test
    fun cancellationWinsWhileSavingFallbackDiagnostic() = runTest {
        coEvery { engine.download(any(), any(), any()) } throws IllegalStateException("download failed")
        every { jobs.fail(job.id, "download failed") } throws org.springframework.dao.DataIntegrityViolationException("invalid diagnostic")
        every { jobs.fail(job.id, "Failure details unavailable") } returns false
        processor().process(job)
        verify(exactly = 1) { jobs.fail(job.id, "Failure details unavailable") }
        verify(exactly = 0) { telegram.editFailure(any(), any(), any(), any(), any()) }
    }

    @Test
    fun completionWriteFailureDoesNotRepeatDelivery() = runTest {
        every { jobs.complete(job.id, "file") } throws IllegalStateException("write failed")
        processor().process(job)
        coVerify(exactly = 1) { sender.send(any(), any()) }
        verify(exactly = 1) { jobs.fail(job.id, "write failed") }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun cancellationAfterClaimSkipsTheEntireDownload() = runTest {
        every { jobs.statusOf(job.id) } returns DownloadJobStatus.CANCELLED_BY_USER
        processor().process(job)
        verify(exactly = 0) { cache.find(any()) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        verify(exactly = 0) { jobs.complete(any(), any()) }
    }

    @Test
    fun recordsFailureWhenInitialStatusCheckThrows() = runTest {
        every { jobs.statusOf(job.id) } throws IllegalStateException("status unavailable")
        processor().process(job)
        verify { jobs.fail(job.id, "status unavailable") }
        verify(exactly = 0) { cache.find(any()) }
    }

    @Test
    fun cancellationCleansAndLeavesProcessingForRestart() = runTest {
        coEvery { engine.download(any(), any(), any()) } throws CancellationException("stopping")
        assertFailsWith<CancellationException> { processor().process(job) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun singleAudioChecksCompatiblePlaylistBeforeDownloading() = runTest {
        val sources = testSourceRegistry()
        val base = requireNotNull(sources.resolve("https://youtu.be/clip").audio)
        val key = "${base.cacheKey}:audio:128K"
        val request = sources.media(base.platform).select(base, MediaSelection.Audio("128K")).copy(cacheKey = key)
        val single = job(request)
        every { cache.findAudio(mapOf("clip" to key), match { it.presetName == "youtube_playlist_audio_128" }) } returns mapOf("clip" to "staged")
        coEvery { sender.sendCached(DeliveryContext.fromJob(single), OutputType.AUDIO, "staged") } returns "staged"

        processor().process(single)

        verify { jobs.complete(single.id, "staged") }
        coVerify(exactly = 0) { engine.prepare(any()) }
    }

    @Test
    fun cacheHitSkipsDownload() = runTest {
        every { cache.find(any()) } returns "cached"
        coEvery { sender.sendCached(DeliveryContext.fromJob(job), OutputType.AUDIO, "cached") } returns "cached"
        processor().process(job)
        verify { jobs.complete(job.id, "cached") }
        coVerify(exactly = 0) {
            engine.inspect(any())
            engine.prepare(any())
        }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun statusUpdateFailureDoesNotTurnSuccessfulDeliveryIntoFailure() = runTest {
        every { telegram.deleteMessage(any(), any()) } throws IllegalStateException("message gone")
        processor().process(job)
        verify { jobs.complete(job.id, "file") }
        verify(exactly = 0) { jobs.fail(any(), any()) }
    }

    @Test
    fun invalidCachedFileFallsBackToFreshDownload() = runTest {
        every { cache.find(any()) } returns "stale"
        coEvery { sender.sendCached(DeliveryContext.fromJob(job), OutputType.AUDIO, "stale") } returns null
        processor().process(job)
        coVerify(exactly = 1) { engine.download(any(), any(), any()) }
        verify { jobs.complete(job.id, "file") }
    }

    @Test
    fun cacheNetworkFailureDoesNotDownloadAndUploadAgain() = runTest {
        every { cache.find(any()) } returns "cached"
        coEvery { sender.sendCached(DeliveryContext.fromJob(job), OutputType.AUDIO, "cached") } throws TelegramSendException(
            errorCode = 500,
            description = "server unavailable",
        )
        processor().process(job)
        verify { jobs.fail(job.id, any()) }
        coVerify(exactly = 0) { engine.download(any(), any(), any()) }
    }

    @Test
    fun videoPassesThroughCompatibilityCheckBeforeUpload() = runTest {
        val job = job(audioSelection.copy(outputType = OutputType.VIDEO))
        val videoSpec = assertIs<SinglePlan>(job.spec)
        coEvery { engine.prepare(videoSpec) } returns prepared
        every { preflight.check(videoSpec, prepared.metadata) } returns DownloadPreflightDecision.Allowed(videoSpec)
        val raw = DownloadedFile(root.resolve("raw"), 10)
        val compatible = DownloadedFile(root.resolve("compatible"), 9)
        coEvery { engine.download(videoSpec, prepared, any()) } returns raw
        coEvery { video.prepare(raw, any(), 1) } returns compatible
        processor().process(job)
        coVerify { sender.send(DeliveryContext.fromJob(job), MediaArtifact.Video(compatible.file)) }
        verify { jobs.complete(job.id, "file") }
    }

    @Test
    fun sourceAuthenticationFailureHasSafeUserStatus() = runTest {
        coEvery { engine.prepare(any()) } throws
            com.nkudrin713.kradnik.ytdlp.YtDlpAuthenticationRequiredException("login needed")
        processor().process(job)
        verify { telegram.editFailure(com.nkudrin713.kradnik.download.delivery.MessageAddress.Chat(2, 3), telegramMessages().text(job.recipient.language, TelegramDownloadStatus.AUTHENTICATION_REQUIRED.message), any(), job.recipient.language, 1) }
        verify { jobs.fail(job.id, "login needed") }
    }

    @Test
    fun rejectsOversizedAudioEvenWhenTheSourceUnderreportsItsSize() = runTest {
        coEvery { engine.download(spec, prepared, any()) } answers {
            DownloadedFile(arg<Path>(2).resolve("large.mp3").apply { writeText("a".repeat(101)) }, 1)
        }

        processor().process(job)

        verify { jobs.fail(job.id, any()) }
        coVerify(exactly = 0) { sender.send(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun unknownAudioDurationStillRejectsKnownOversizeBeforeDownloading() = runTest {
        val metadata = mockk<MediaMetadata>(relaxed = true)
        every { metadata.duration } returns null
        every { metadata.filesize } returns 101
        coEvery { engine.prepare(spec) } returns YtDlpPreparedSource(metadata)
        val limits = TelegramUploadLimits(100)

        processor(DownloadPreflightService(AudioUploadPlanner(limits), limits)).process(job)

        verify { jobs.fail(job.id, any()) }
        coVerify(exactly = 0) { engine.download(any(), any(), any()) }
        coVerify(exactly = 0) { sender.send(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun imagesAreNotRejectedByAggregateSingleFileSizeLimit() = runTest {
        val job = job(audioSelection.copy(outputType = OutputType.IMAGES))
        coEvery { engine.prepare(any()) } returns prepared
        every { preflight.check(any(), any()) } answers { DownloadPreflightDecision.Allowed(firstArg()) }
        coEvery { engine.download(any(), any(), any()) } returns
            DownloadedFile(root.resolve("first.jpg"), 150, listOf(root.resolve("second.jpg")))

        processor().process(job)

        coVerify(exactly = 1) { sender.send(any(), MediaArtifact.Photos(listOf(root.resolve("first.jpg"), root.resolve("second.jpg")))) }
        coVerify(exactly = 0) { video.prepare(any(), any(), any()) }
        verify { jobs.complete(job.id, "file") }
    }

    @Test
    fun cancelledCompletionDoesNotDeleteStatusOrMarkFailed() = runTest {
        every { jobs.complete(job.id, "file") } returns false

        processor().process(job)

        coVerify(exactly = 1) { sender.send(any(), any()) }
        verify(exactly = 0) { telegram.deleteMessage(any(), any()) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun userCancellationCleansWithoutCompletionOrFailure() = runTest {
        coEvery { engine.download(any(), any(), any()) } throws CancellationException("cancelled")
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING andThen DownloadJobStatus.CANCELLED_BY_USER

        processor().process(job)

        verify(exactly = 0) { jobs.fail(any(), any()) }
        verify(exactly = 0) { jobs.complete(any(), any()) }
        assertFalse(root.resolve("1").exists())
    }

    @Test
    fun savesAudioUnderTheBitrateApprovedAfterMetadataChanged() = runTest {
        val request = audioSelection.copy(cacheKey = "youtube:video:id:audio:youtube_audio:audio:128K")
        val adjusted = request.withAudioQuality("64K")
        coEvery { engine.prepare(request) } returns prepared
        every { preflight.check(request, prepared.metadata) } returns DownloadPreflightDecision.Allowed(adjusted)
        coEvery { engine.download(adjusted, prepared, any()) } returns DownloadedFile(root.resolve("track.mp3").apply { writeText("audio") }, 10)
        every { jobs.complete(1, "file", "youtube:video:id:audio:youtube_audio:audio:64K") } returns true

        processor().process(job(request))

        verify { jobs.complete(1, "file", "youtube:video:id:audio:youtube_audio:audio:64K") }
        assertEquals("youtube:video:id:audio:youtube_audio:audio:128K", request.cacheKey)
    }

    @Test
    fun queuedJobKeepsItsPersistedFormatArgumentsAndVersionedCacheKey() = runTest {
        val job = job(
            audioSelection.copy(
                source = audioSelection.source.copy(
                    presetName = "legacy-preset",
                    extractor = ExtractorSettings(
                        formatSelector = "legacy-format",
                        extraArgs = listOf("-x", "--audio-quality", "40K"),
                    ),
                ),
                cacheKey = "existing:telegram-video-h264-v1",
            ),
        )
        val savedSpec = assertIs<SinglePlan>(job.spec)
        coEvery { engine.prepare(savedSpec) } returns prepared
        every { preflight.check(savedSpec, prepared.metadata) } returns DownloadPreflightDecision.Allowed(savedSpec)
        coEvery { engine.download(savedSpec, prepared, any()) } returns DownloadedFile(root.resolve("legacy.mp3").apply { writeText("audio") }, 10)

        processor().process(job)

        coVerify { engine.download(savedSpec, prepared, any()) }
        verify { jobs.complete(job.id, "file") }
        assertEquals("existing:telegram-video-h264-v1", job.spec.cacheKey)
        assertEquals(listOf("-x", "--audio-quality", "40K"), job.spec.source.requireExtractor().extraArgs)
    }

    @Test
    fun passesAudioMetadataInArtifact() = runTest {
        every { prepared.metadata.track } returns "Track"
        every { prepared.metadata.artist } returns "Artist"
        every { prepared.metadata.duration } returns BigDecimal("120.9")
        val job = job(audioSelection.copy(postText = "Saved text"))
        val postSpec = assertIs<SinglePlan>(job.spec)
        coEvery { engine.prepare(postSpec) } returns prepared
        every { preflight.check(postSpec, prepared.metadata) } returns DownloadPreflightDecision.Allowed(postSpec)
        coEvery { engine.download(postSpec, prepared, any()) } returns DownloadedFile(root.resolve("audio.mp3").apply { writeText("audio") }, 5)

        processor().process(job)

        coVerify {
            sender.send(
                DeliveryContext.Chat(2, postText = "Saved text"),
                match {
                    it is MediaArtifact.Audio && it.metadata.title == "Track" &&
                        it.metadata.performer == "Artist" && it.metadata.durationSeconds == 120
                },
            )
        }
        coVerifyOrder {
            engine.prepare(postSpec)
            preflight.check(postSpec, prepared.metadata)
            engine.download(postSpec, prepared, any())
            sender.send(any(), any())
            jobs.complete(job.id, "file")
        }
    }
}
