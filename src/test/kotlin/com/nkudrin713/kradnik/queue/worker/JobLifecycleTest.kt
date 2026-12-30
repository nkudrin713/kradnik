package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadPhase
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.observability.RuntimeError
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobClaim
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.source.testSourceRegistry
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.sender.TelegramJobProgress
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.springframework.transaction.CannotCreateTransactionException
import java.sql.SQLTransientConnectionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JobLifecycleTest {
    private val jobs = mockk<JobStore>(relaxed = true)
    private val sender = mockk<TelegramSender>(relaxed = true)
    private val lifecycle = JobLifecycle(jobs, TelegramJobProgress(sender, telegramMessages(), jobs, mockk(relaxed = true)), testSourceRegistry())

    @Test
    fun everyWorkflowPhaseReachesTelemetryIndependentlyOfTelegramDelivery() {
        val phases = mutableListOf<Pair<Long, DownloadPhase>>()
        val telemetry = object : BotTelemetry {
            override fun phase(jobId: Long, phase: DownloadPhase) {
                phases += jobId to phase
            }
        }
        val notifications = mockk<TelegramJobProgress>()
        val lifecycle = JobLifecycle(jobs, notifications, testSourceRegistry(), telemetry)
        val delivered = mutableListOf<DownloadPhase>()
        every { notifications.forJob(any()) } returns JobProgress { delivered += it }
        val progress = lifecycle.progress(DownloadJob(recipient = JobRecipient(0, 0), id = 42, spec = testSpec()))
        DownloadPhase.entries.forEach(progress::update)
        assertEquals(DownloadPhase.entries.toList(), delivered)
        assertEquals(DownloadPhase.entries.map { 42L to it }, phases)
        every { notifications.forJob(any()) } returns JobProgress { throw IllegalStateException("delivery failed") }
        assertFailsWith<IllegalStateException> { lifecycle.progress(DownloadJob(recipient = JobRecipient(0, 0), id = 43, spec = testSpec())).update(DownloadPhase.UPLOADING) }
        assertEquals(43L to DownloadPhase.UPLOADING, phases.last())
    }

    @Test
    fun onlyRecordedFailuresContributeToJobStatistics() = runTest {
        val telemetry = mockk<BotTelemetry>(relaxed = true)
        val notifications = mockk<TelegramJobProgress>(relaxed = true)
        val lifecycle = JobLifecycle(jobs, notifications, testSourceRegistry(), telemetry)
        val job = DownloadJob(recipient = JobRecipient(0, 2), id = 1, spec = testSpec())
        every { jobs.fail(JobClaim(1, null), any()) } returnsMany listOf(false, true, true)
        lifecycle.fail(job, DownloadFailure(DownloadFailureReason.TOO_LARGE, "cancelled first"))
        lifecycle.fail(job, DownloadFailure(DownloadFailureReason.DELIVERY_FAILED, "private video"))
        lifecycle.fail(job, java.sql.SQLException("connection lost"))
        verify(exactly = 0) { telemetry.error(RuntimeError.JOB_SIZE) }
        verify(exactly = 1) { telemetry.error(RuntimeError.JOB_DELIVERY) }
        verify(exactly = 1) { telemetry.error(RuntimeError.JOB_DATABASE) }
        verify { notifications.failed(job, DownloadFailureReason.DATABASE_FAILED, 0) }
    }

    @Test
    fun notificationExceptionDoesNotUndoConfirmedDelivery() = runTest {
        val job = DownloadJob(recipient = JobRecipient(1, 2), id = 1, spec = testSpec())
        val notifications = mockk<TelegramJobProgress>()
        every { notifications.completed(job) } throws IllegalStateException("notification unavailable")
        every { jobs.complete(job.claim, "receipt") } returns true

        assertTrue(JobLifecycle(jobs, notifications, testSourceRegistry()).complete(job, DeliveryResult.Single("receipt")))

        verify(exactly = 1) { notifications.completed(job) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
    }

    @Test
    fun failureCannotOverwriteCancellationOrItsStatus() = runTest {
        val job = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 3), id = 1, spec = testSpec())
        every { jobs.fail(job.claim, any()) } returns false
        every { jobs.complete(job.claim, any()) } returns false
        lifecycle.fail(job, DownloadFailure(DownloadFailureReason.TOO_LARGE, "limit"))
        assertFalse(lifecycle.complete(job, DeliveryResult.Single("file")))
        verify(exactly = 0) { sender.editStatus(any(), any(), any()) }
        verify(exactly = 0) { sender.editFailure(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { sender.deleteMessage(any(), any()) }
    }

    @Test
    fun sourceFailurePublishesOneActionableStatusForSinglesAndPlaylists() = runTest {
        val single = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 3), id = 1, spec = testSpec())
        val playlist = DownloadJob(
            recipient = JobRecipient(0, 2),
            statusAddress = MessageAddress.Chat(2, 4),
            id = 2,
            spec = PlaylistPlan(source = testSpec().source, entries = emptyList(), cacheKey = testSpec().cacheKey),
        )
        every { jobs.fail(any(), any()) } returns true
        val failure = DownloadFailure(DownloadFailureReason.AUTHENTICATION_REQUIRED, "login")
        lifecycle.fail(single, failure)
        lifecycle.fail(playlist, failure)
        verify { sender.editFailure(MessageAddress.Chat(2, 3), telegramMessages().text(single.recipient.language, MessageKey.STATUS_AUTHENTICATION_REQUIRED), any(), single.recipient.language, 1) }
        verify { sender.editFailure(MessageAddress.Chat(2, 4), telegramMessages().text(playlist.recipient.language, MessageKey.STATUS_AUTHENTICATION_REQUIRED), any(), playlist.recipient.language, playlist.id) }
    }

    @Test
    fun actionableFailuresReachChatAndInlineStatusesInEveryLanguage() = runTest {
        every { jobs.fail(any(), any()) } returns true
        val messages = mapOf(
            DownloadFailureReason.FORMAT_UNAVAILABLE to MessageKey.STATUS_FORMAT_UNAVAILABLE,
            DownloadFailureReason.AUTHENTICATION_REQUIRED to MessageKey.STATUS_AUTHENTICATION_REQUIRED,
            DownloadFailureReason.SOURCE_UNAVAILABLE to MessageKey.STATUS_SOURCE_UNAVAILABLE,
            DownloadFailureReason.SOURCE_RATE_LIMITED to MessageKey.STATUS_SOURCE_RATE_LIMITED,
            DownloadFailureReason.SOURCE_REQUEST_FAILED to MessageKey.STATUS_SOURCE_REQUEST_FAILED,
            DownloadFailureReason.SOURCE_TIMEOUT to MessageKey.STATUS_SOURCE_TIMEOUT,
            DownloadFailureReason.METADATA_UNAVAILABLE to MessageKey.ERROR_METADATA_UNAVAILABLE,
        )
        for (language in BotLanguage.entries) {
            for ((reason, key) in messages) {
                val chat = DownloadJob(
                    recipient = JobRecipient(0, 2, language = language),
                    statusAddress = MessageAddress.Chat(2, 3),
                    id = 1,
                    spec = testSpec(),
                )
                val inline = DownloadJob(
                    recipient = JobRecipient(0, 0, language = language),
                    statusAddress = MessageAddress.Inline("inline"),
                    id = 2,
                    spec = testSpec(),
                )
                lifecycle.fail(chat, DownloadFailure(reason, "Private diagnostic"))
                lifecycle.fail(inline, DownloadFailure(reason, "Private diagnostic"))
                verify { sender.editFailure(MessageAddress.Chat(2, 3), telegramMessages().text(language, key), any(), language, 1) }
                verify { sender.editFailure(MessageAddress.Inline("inline"), telegramMessages().text(language, key), any(), language, 2) }
            }
        }
    }

    @Test
    fun stopsAfterThreeAttemptsWithoutPublishingSuccess() = runTest {
        val job = DownloadJob(id = 1, recipient = JobRecipient(1, 2), spec = testSpec(), statusAddress = MessageAddress.Chat(2, 3))
        every { jobs.complete(job.claim, "file") } throws CannotCreateTransactionException("offline", SQLTransientConnectionException())

        assertFailsWith<CannotCreateTransactionException> { lifecycle.complete(job, DeliveryResult.Single("file")) }

        verify(exactly = 3) { jobs.complete(job.claim, "file") }
        verify(exactly = 0) { sender.deleteMessage(any(), any()) }
    }

    @Test
    fun permanentErrorsAndCancellationStopImmediately() = runTest {
        val job = DownloadJob(id = 1, recipient = JobRecipient(1, 2), spec = testSpec())
        val cancelled = CancellationException("cancelled").apply { initCause(SQLTransientConnectionException()) }
        every { jobs.complete(job.claim, "file") } throws cancelled
        every { jobs.fail(job.claim, "bad input") } throws IllegalArgumentException("invalid")

        assertFailsWith<CancellationException> { lifecycle.complete(job, DeliveryResult.Single("file")) }
        assertFailsWith<IllegalArgumentException> { lifecycle.fail(job, IllegalStateException("bad input")) }

        verify(exactly = 1) { jobs.complete(job.claim, "file") }
        verify(exactly = 1) { jobs.fail(job.claim, "bad input") }
    }

    @Test
    fun retriesStatusWritesAfterLosingTheDatabaseConnection() = runTest {
        val completed = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 3), id = 1, spec = testSpec())
        val failed = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 5), id = 4, spec = testSpec())
        val outage = CannotCreateTransactionException("database unavailable", SQLTransientConnectionException())
        every { jobs.complete(completed.claim, "file") } throws outage andThen true
        every { jobs.fail(failed.claim, "source failed") } throws outage andThen true

        assertTrue(lifecycle.complete(completed, DeliveryResult.Single("file")))
        assertTrue(lifecycle.fail(failed, IllegalStateException("source failed")))

        verify(exactly = 2) { jobs.complete(completed.claim, "file") }
        verify(exactly = 2) { jobs.fail(failed.claim, "source failed") }
        verify(exactly = 1) { sender.deleteMessage(2, 3) }
        verify(exactly = 1) { sender.editFailure(MessageAddress.Chat(2, 5), any(), any(), failed.recipient.language, 4) }
    }
}
