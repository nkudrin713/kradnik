package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.DownloadEngine
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.download.telegram.TelegramJobProgress
import com.nkudrin713.kradnik.download.testPlatformResolver
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.telegram.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JobLifecycleTest {
    private val jobs = mockk<JobStore>(relaxed = true)
    private val sender = mockk<TelegramSender>(relaxed = true)
    private val lifecycle = JobLifecycle(jobs, TelegramJobProgress(sender, telegramMessages(), jobs, mockk(relaxed = true), DownloadEngine(testPlatformResolver())))

    @Test
    fun notificationExceptionDoesNotUndoConfirmedDelivery() {
        val job = DownloadJob(recipient = JobRecipient(1, 2), id = 1, spec = testSpec())
        val notifications = mockk<JobNotifications>()
        every { notifications.completed(job) } throws IllegalStateException("notification unavailable")
        every { jobs.complete(job.id, "receipt") } returns true

        assertTrue(JobLifecycle(jobs, notifications).complete(job, "receipt"))

        verify(exactly = 1) { notifications.completed(job) }
        verify(exactly = 0) { jobs.fail(any(), any()) }
    }

    @Test
    fun failureCannotOverwriteCancellationOrItsStatus() {
        val job = DownloadJob(recipient = JobRecipient(0, 2), statusAddress = MessageAddress.Chat(2, 3), id = 1, spec = testSpec())
        every { jobs.fail(job.id, any()) } returns false
        every { jobs.complete(job.id, any()) } returns false
        lifecycle.fail(job, DownloadFailure(DownloadFailureReason.TOO_LARGE, "limit"))
        assertFalse(lifecycle.complete(job, "file"))
        verify(exactly = 0) { sender.editStatus(any<Long>(), any(), any(), any()) }
        verify(exactly = 0) { sender.editFailure(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { sender.deleteMessage(any(), any()) }
    }

    @Test
    fun sourceFailureHasDifferentSingleAndPlaylistPresentation() {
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
        verify { sender.editStatus(MessageAddress.Chat(2, 4), TelegramDownloadStatus.ERROR, playlist.recipient.language) }
    }

    @Test
    fun actionableFailuresReachChatAndInlineStatusesInEveryLanguage() {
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
}
