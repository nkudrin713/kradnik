package com.nkudrin713.kradnik.download.telegram

import com.nkudrin713.kradnik.download.choice.CreateDownloadRetryCommand
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSessionService
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.progress.PlaylistProgress
import com.nkudrin713.kradnik.download.progress.PlaylistSummary
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.TelegramSender
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

@Component
class TelegramJobProgress(private val sender: TelegramSender, private val messages: Messages, private val jobs: JobStore, private val retrySessions: DownloadChoiceSessionService) : JobNotifications {
    private val logger = LoggerFactory.getLogger(javaClass)

    override fun forJob(job: DownloadJob): JobProgress = object : JobProgress {
        private var lastUpdate = 0L
        private var longWaitWarning: String? = null

        private fun withWarning(text: String): String = longWaitWarning?.let { "$text\n\n$it" } ?: text

        override fun update(phase: DownloadPhase) {
            bestEffort(job) {
                val address = job.statusAddress ?: return@bestEffort
                val status = when (phase) {
                    DownloadPhase.DOWNLOADING -> TelegramDownloadStatus.DOWNLOADING
                    DownloadPhase.PACKING -> TelegramDownloadStatus.PACKING
                    DownloadPhase.UPLOADING -> TelegramDownloadStatus.UPLOADING
                }
                if (job.spec is PlaylistPlan) {
                    sender.editPlaylistProgress(address, withWarning(messages.text(job.recipient.language, status.message)), job.id, job.recipient.language) {
                        jobs.statusOf(job.id) == DownloadJobStatus.PROCESSING
                    }
                } else {
                    sender.editJobStatus(address, status, job.id, job.recipient.language)
                }
            }
        }

        @Synchronized
        override fun playlist(progress: PlaylistProgress) {
            bestEffort(job) {
                val newWarning = progress.longWait && longWaitWarning == null
                if (newWarning) {
                    val message = if (progress.total == 1) MessageKey.PLAYLIST_LONG_ITEM_WARNING else MessageKey.PLAYLIST_LONG_WARNING
                    longWaitWarning = messages.text(job.recipient.language, message)
                }
                val now = System.nanoTime()
                if (!newWarning && lastUpdate != 0L && now - lastUpdate < 5_000_000_000L) return@bestEffort
                lastUpdate = now
                val text = messages.text(job.recipient.language, MessageKey.PLAYLIST_PROGRESS, progress.successful + progress.failed, progress.total, progress.successful, progress.failed)
                val active = progress.active.take(2).joinToString("\n") { "${it.position}. ${it.title.take(160)}" }
                val detail = if (active.isBlank()) "" else "\n\n" + messages.text(job.recipient.language, MessageKey.PLAYLIST_ACTIVE_ITEMS, active)
                val address = job.statusAddress ?: return@bestEffort
                sender.editPlaylistProgress(address, withWarning(text + detail), job.id, job.recipient.language) { jobs.statusOf(job.id) == DownloadJobStatus.PROCESSING }
            }
        }
    }

    override fun completed(job: DownloadJob) {
        if (job.spec is PlaylistPlan) return
        val address = job.statusAddress as? MessageAddress.Chat ?: return
        bestEffort(job) { sender.deleteMessage(address.chatId, address.messageId) }
    }

    override fun failed(job: DownloadJob, reason: DownloadFailureReason?, retryCount: Int) {
        val address = job.statusAddress ?: return
        val key = when (reason) {
            DownloadFailureReason.STORAGE_UNAVAILABLE -> MessageKey.PLAYLIST_STORAGE_UNAVAILABLE
            DownloadFailureReason.DISK_FULL -> MessageKey.PLAYLIST_DISK_FULL
            DownloadFailureReason.ARCHIVE_FAILED -> MessageKey.PLAYLIST_ARCHIVE_FAILED
            DownloadFailureReason.DELIVERY_FAILED -> if (job.spec is PlaylistPlan) MessageKey.PLAYLIST_UPLOAD_FAILED else MessageKey.STATUS_ERROR
            DownloadFailureReason.TOO_LARGE -> if ((job.spec as? PlaylistPlan)?.deliveryMode == PlaylistDeliveryMode.ZIP) MessageKey.ERROR_PLAYLIST_ZIP_TOO_LARGE else MessageKey.STATUS_REJECTED_TOO_LARGE
            else -> TelegramDownloadStatus.forFailure(reason).message
        }
        bestEffort(job) {
            val text = messages.text(job.recipient.language, key)
            if (retryCount > 0) {
                sender.editPlaylistReport(address, text, job.id, job.recipient.language, retryCount, includeZip = false)
            } else {
                sender.editFailure(address, text, retryToken(job, address), job.recipient.language, job.id)
            }
        }
    }

    override fun playlistSummary(job: DownloadJob, summary: PlaylistSummary) {
        val language = job.recipient.language
        if (summary.playbackHint) {
            bestEffort(job) { sender.sendMessage(job.recipient.chatId, messages.text(language, MessageKey.PLAYLIST_PLAYBACK_HINT)) }
        }
        bestEffort(job) {
            if (summary.failures.isEmpty()) {
                job.statusAddress?.let {
                    sender.editFinalMessage(it, messages.text(language, MessageKey.PLAYLIST_COMPLETED, summary.successful, summary.total))
                }
                return@bestEffort
            }
            val header = if (summary.successful == 0) {
                messages.text(language, MessageKey.PLAYLIST_ALL_FAILED)
            } else {
                messages.text(language, MessageKey.PLAYLIST_PARTIAL_SUCCESS, summary.successful, summary.total)
            }
            val report = PlaylistFailureReport(messages).render(header, summary.failures, language)
            val token = if (summary.successful == 0) job.statusAddress?.let { retryToken(job, it) } else null
            publishReport(job, report, summary.retryCount, summary.includeZip, token)
        }
    }

    private fun retryToken(job: DownloadJob, address: MessageAddress): UUID? = try {
        retrySessions.createRetry(
            CreateDownloadRetryCommand(
                job.recipient.userId,
                job.recipient.chatId,
                job.telegramUpdateId ?: 0,
                job.recipient.requestMessageId ?: 0,
                (address as? MessageAddress.Chat)?.messageId,
                (address as? MessageAddress.Inline)?.inlineMessageId,
                job.recipient.language,
                job.spec.source.ref.originalUrl,
            ),
        ).token
    } catch (error: Exception) {
        logger.warn("JOB[{}] retry button persistence failed", job.id, error)
        null
    }

    private fun publishReport(job: DownloadJob, report: List<String>, retryCount: Int, includeZip: Boolean, repeatToken: UUID?) {
        val address = job.statusAddress
        if (address == null) {
            sendReport(job, report.first(), retryCount, includeZip)
            report.drop(1).forEach { sender.sendHtmlMessage(job.recipient.chatId, it) }
            return
        }
        try {
            if (retryCount > 0 || repeatToken != null) {
                sender.editPlaylistReport(address, report.first(), job.id, job.recipient.language, retryCount, includeZip, repeatToken)
            } else {
                sender.editFinalMessage(address, report.first(), html = true)
            }
        } catch (error: Exception) {
            logger.warn("JOB[{}] final status edit failed; sending report separately", job.id, error)
            sendReport(job, report.first(), retryCount, includeZip)
        }
        report.drop(1).forEach { sender.sendHtmlMessage(job.recipient.chatId, it) }
    }

    private fun sendReport(job: DownloadJob, html: String, retryCount: Int, includeZip: Boolean) {
        if (retryCount > 0) {
            sender.sendPlaylistReport(job.recipient.chatId, html, job.id, job.recipient.language, retryCount, includeZip)
        } else {
            sender.sendHtmlMessage(job.recipient.chatId, html)
        }
    }

    private fun bestEffort(job: DownloadJob, action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            logger.warn("JOB[{}] status update failed", job.id, error)
        }
    }
}
