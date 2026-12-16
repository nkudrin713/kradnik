package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.delivery.DeliveryResult
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.download.telegram.TelegramJobProgress
import com.nkudrin713.kradnik.download.testSourceRegistry
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.observability.RuntimeError
import com.nkudrin713.kradnik.telegram.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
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
        val notifications = mockk<JobNotifications>()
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
        val notifications = mockk<JobNotifications>(relaxed = true)
        val lifecycle = JobLifecycle(jobs, notifications, testSourceRegistry(), telemetry)
        val job = DownloadJob(recipient = JobRecipient(0, 2), id = 1, spec = testSpec())
        every { jobs.fail(1, any()) } returnsMany listOf(false, true, true)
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
        val notifications = mockk<JobNotifications>()
        every { notifications.completed(job) } throws IllegalStateException("notification unavailable")
        every { jobs.complete(job.id, "receipt") } returns true

        assertTrue(JobLifecycle(jobs, notifications, testSourceRegistry()).complete(job, DeliveryResult.Single("receipt")))

        verify(exactly = 1) { notifications.completed(job) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
    }

    @Test
    fun failureCannotOverwriteCancellationOrItsStatus() = runTest {
        val job = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 3), id = 1, spec = testSpec())
        every { jobs.fail(job.id, any()) } returns false
        every { jobs.complete(job.id, any()) } returns false
        lifecycle.fail(job, DownloadFailure(DownloadFailureReason.TOO_LARGE, "limit"))
        assertFalse(lifecycle.complete(job, DeliveryResult.Single("file")))
        verify(exactly = 0) { sender.editStatus(any<Long>(), any(), any(), any()) }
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
        verify { sender.editFailure(MessageAddress.Chat(2, 3), telegramMessages().text(single.recipient.language, TelegramDownloadStatus.AUTHENTICATION_REQUIRED.message), any(), single.recipient.language, 1) }
        verify { sender.editFailure(MessageAddress.Chat(2, 4), telegramMessages().text(playlist.recipient.language, TelegramDownloadStatus.AUTHENTICATION_REQUIRED.message), any(), playlist.recipient.language, playlist.id) }
    }

    @Test
    fun actionableFailuresReachChatAndInlineStatusesInEveryLanguage() = runTest {
        every { jobs.fail(any(), any()) } returns true
        val statuses = mapOf(
            DownloadFailureReason.FORMAT_UNAVAILABLE to TelegramDownloadStatus.FORMAT_UNAVAILABLE,
            DownloadFailureReason.AUTHENTICATION_REQUIRED to TelegramDownloadStatus.AUTHENTICATION_REQUIRED,
            DownloadFailureReason.SOURCE_UNAVAILABLE to TelegramDownloadStatus.SOURCE_UNAVAILABLE,
            DownloadFailureReason.SOURCE_RATE_LIMITED to TelegramDownloadStatus.SOURCE_RATE_LIMITED,
            DownloadFailureReason.SOURCE_REQUEST_FAILED to TelegramDownloadStatus.SOURCE_REQUEST_FAILED,
            DownloadFailureReason.SOURCE_TIMEOUT to TelegramDownloadStatus.SOURCE_TIMEOUT,
            DownloadFailureReason.METADATA_UNAVAILABLE to TelegramDownloadStatus.METADATA_UNAVAILABLE,
        )
        for (language in BotLanguage.entries) {
            for ((reason, status) in statuses) {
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
                verify { sender.editFailure(MessageAddress.Chat(2, 3), telegramMessages().text(language, status.message), any(), language, 1) }
                verify { sender.editFailure(MessageAddress.Inline("inline"), telegramMessages().text(language, status.message), any(), language, 2) }
            }
        }
    }

    @Test
    fun stopsAfterThreeAttemptsWithoutPublishingSuccess() = runTest {
        val job = DownloadJob(id = 1, recipient = JobRecipient(1, 2), spec = testSpec(), statusAddress = MessageAddress.Chat(2, 3))
        every { jobs.complete(job.id, "file") } throws CannotCreateTransactionException("offline", SQLTransientConnectionException())

        assertFailsWith<CannotCreateTransactionException> { lifecycle.complete(job, DeliveryResult.Single("file")) }

        verify(exactly = 3) { jobs.complete(job.id, "file") }
        verify(exactly = 0) { sender.deleteMessage(any(), any()) }
    }

    @Test
    fun permanentErrorsAndCancellationStopImmediately() = runTest {
        val job = DownloadJob(id = 1, recipient = JobRecipient(1, 2), spec = testSpec())
        val cancelled = CancellationException("cancelled").apply { initCause(SQLTransientConnectionException()) }
        every { jobs.complete(job.id, "file") } throws cancelled
        every { jobs.fail(job.id, "bad input") } throws IllegalArgumentException("invalid")

        assertFailsWith<CancellationException> { lifecycle.complete(job, DeliveryResult.Single("file")) }
        assertFailsWith<IllegalArgumentException> { lifecycle.fail(job, IllegalStateException("bad input")) }

        verify(exactly = 1) { jobs.complete(job.id, "file") }
        verify(exactly = 1) { jobs.fail(job.id, "bad input") }
    }

    @Test
    fun retriesStatusWritesAfterLosingTheDatabaseConnection() = runTest {
        val completed = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 3), id = 1, spec = testSpec())
        val failed = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 5), id = 4, spec = testSpec())
        val outage = CannotCreateTransactionException("database unavailable", SQLTransientConnectionException())
        every { jobs.complete(completed.id, "file") } throws outage andThen true
        every { jobs.fail(failed.id, "source failed") } throws outage andThen true

        assertTrue(lifecycle.complete(completed, DeliveryResult.Single("file")))
        assertTrue(lifecycle.fail(failed, IllegalStateException("source failed")))

        verify(exactly = 2) { jobs.complete(completed.id, "file") }
        verify(exactly = 2) { jobs.fail(failed.id, "source failed") }
        verify(exactly = 1) { sender.deleteMessage(2, 3) }
        verify(exactly = 1) { sender.editFailure(MessageAddress.Chat(2, 5), any(), any(), failed.recipient.language, 4) }
    }
}
