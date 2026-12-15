package com.nkudrin713.kradnik.download.telegram

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.choice.CreateDownloadRetryCommand
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSessionService
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.delivery.PlaylistDeliveryResult
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.playlist.PlaylistEmptyException
import com.nkudrin713.kradnik.download.playlist.PlaylistRetrySelection
import com.nkudrin713.kradnik.download.playlist.PlaylistSizeLimitException
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.progress.PlaylistProgress
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.TelegramSender
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

@Component
class TelegramJobProgress(private val sender: TelegramSender, private val messages: Messages, private val jobs: JobStore, private val retrySessions: DownloadChoiceSessionService, private val engine: SourceRegistry) : JobNotifications {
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
                if (jobs.statusOf(job.id) != DownloadJobStatus.PROCESSING) return@bestEffort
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

    override fun failed(job: DownloadJob, reason: DownloadFailureReason?) {
        val status = when {
            reason == DownloadFailureReason.TOO_LARGE -> TelegramDownloadStatus.REJECTED_TOO_LARGE
            job.spec is PlaylistPlan -> TelegramDownloadStatus.ERROR
            else -> TelegramDownloadStatus.forFailure(reason)
        }

        if (job.spec is PlaylistPlan) {
            bestEffort(job) { sender.editStatus(requireNotNull(job.statusAddress), status, job.recipient.language) }
            return
        }
        bestEffort(job) {
            val address = job.statusAddress ?: return@bestEffort
            sender.editFailure(address, messages.text(job.recipient.language, status.message), retryToken(job, address), job.recipient.language, job.id)
        }
    }

    override fun playlistSummary(job: DownloadJob, result: PlaylistDeliveryResult) {
        val plan = job.playlistPlan()
        if (plan.deliveryMode == PlaylistDeliveryMode.AUDIO_MESSAGES && result.successfulCount > 1) {
            bestEffort(job) { sender.sendMessage(job.recipient.chatId, messages.text(job.recipient.language, MessageKey.PLAYLIST_PLAYBACK_HINT)) }
        }
        bestEffort(job) {
            val address = job.statusAddress
            if (result.failedCount == 0) {
                address?.let {
                    sender.editFinalMessage(it, messages.text(job.recipient.language, MessageKey.PLAYLIST_COMPLETED, result.successfulCount, plan.entries.size))
                }
                return@bestEffort
            }
            val header = messages.text(job.recipient.language, MessageKey.PLAYLIST_PARTIAL_SUCCESS, result.successfulCount, plan.entries.size)
            val report = PlaylistFailureReport(messages, engine).render(header, plan.entries, result.failures, job.recipient.language)
            publishReport(job, report, result.failures)
        }
    }

    override fun playlistFailure(job: DownloadJob, error: Exception) {
        val plan = job.playlistPlan()
        bestEffort(job) {
            if (error is PlaylistEmptyException) {
                val header = messages.text(job.recipient.language, MessageKey.PLAYLIST_ALL_FAILED)
                val token = job.statusAddress?.let { retryToken(job, it) }
                publishReport(job, PlaylistFailureReport(messages, engine).render(header, plan.entries, error.failures, job.recipient.language), error.failures, token)
                return@bestEffort
            }
            val reason = (error as? DownloadFailure)?.reason
            val key = when {
                reason == DownloadFailureReason.STORAGE_UNAVAILABLE -> MessageKey.PLAYLIST_STORAGE_UNAVAILABLE
                reason == DownloadFailureReason.DISK_FULL -> MessageKey.PLAYLIST_DISK_FULL
                reason == DownloadFailureReason.ARCHIVE_FAILED -> MessageKey.PLAYLIST_ARCHIVE_FAILED
                reason == DownloadFailureReason.DELIVERY_FAILED -> MessageKey.PLAYLIST_UPLOAD_FAILED
                error is PlaylistSizeLimitException && plan.deliveryMode == PlaylistDeliveryMode.ZIP -> MessageKey.ERROR_PLAYLIST_ZIP_TOO_LARGE
                else -> TelegramDownloadStatus.forFailure(reason).message
            }
            val address = job.statusAddress ?: return@bestEffort
            if (plan.deliveryMode == PlaylistDeliveryMode.AUDIO_MESSAGES && reason == DownloadFailureReason.DELIVERY_FAILED) {
                val failedJob = jobs.findById(job.id)
                val remaining = failedJob?.let { PlaylistRetrySelection.entries(it) }.orEmpty()
                if (remaining.isNotEmpty()) {
                    sender.editPlaylistReport(address, messages.text(job.recipient.language, key), job.id, job.recipient.language, remaining.size, includeZip = false)
                    return@bestEffort
                }
            }
            sender.editFailure(address, messages.text(job.recipient.language, key), retryToken(job, address), job.recipient.language, job.id)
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

    private fun publishReport(job: DownloadJob, report: List<String>, failures: List<PlaylistAudioResult>, repeatToken: UUID? = null) {
        val plan = job.playlistPlan()
        val retryCount = PlaylistRetrySelection.entries(plan.entries, failures).size
        val includeZip = plan.deliveryMode == PlaylistDeliveryMode.ZIP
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
