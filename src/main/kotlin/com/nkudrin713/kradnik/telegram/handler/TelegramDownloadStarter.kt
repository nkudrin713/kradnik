package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.DownloadChoiceSelection
import com.nkudrin713.kradnik.choice.DownloadChoiceService
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.DownloadJobService
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.source.PlatformAvailability
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.sender.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Publishes a queued status and delegates job creation and cache identity to
 * [DownloadJobService]. Direct chats receive a new status message; guest downloads reuse their inline message.
 * Failed or duplicate direct-chat jobs remove the new status so no orphaned UI remains.
 */
@Component
class TelegramDownloadStarter(
    private val downloadJobService: DownloadJobService,
    private val sessions: DownloadChoiceService,
    private val jobs: JobStore,
    private val telegramSender: TelegramSender,
    private val availability: PlatformAvailability,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun start(selection: DownloadChoiceSelection.Ready, address: MessageAddress): DownloadJob? {
        availability.requireEnabled(selection.option.spec.platform)
        return when (address) {
            is MessageAddress.Inline -> sessions.enqueue(selection, address)?.also(::showQueuedStatus)

            is MessageAddress.Chat -> startInChat(address.chatId, selection.session.language) { status ->
                sessions.enqueue(selection, status)
            }
        }
    }

    fun retryPlaylist(source: DownloadJob, telegramUserId: Long, telegramUpdateId: Int, deliveryMode: PlaylistDeliveryMode): DownloadJob? {
        availability.requireEnabled(source.spec.platform)
        return startInChat(source.recipient.chatId, source.recipient.language) { status ->
            downloadJobService.createRetryJob(source.id, telegramUserId, status.chatId, telegramUpdateId, status.messageId, deliveryMode)
        }
    }

    private fun startInChat(chatId: Long, language: BotLanguage, create: (MessageAddress.Chat) -> DownloadJob?): DownloadJob? {
        val statusId = telegramSender.sendStatus(chatId, TelegramDownloadStatus.QUEUED, language)
        val created = try {
            create(MessageAddress.Chat(chatId, statusId))
        } catch (error: Exception) {
            deleteStatusBestEffort(chatId, statusId)
            throw error
        }
        if (created == null) {
            deleteStatusBestEffort(chatId, statusId)
            return null
        }
        showQueuedStatus(created)
        return created
    }

    private fun showQueuedStatus(created: DownloadJob) {
        val jobAddress = requireNotNull(created.statusAddress)
        runCatching {
            jobs.queuePosition(created.id)?.let { position ->
                telegramSender.editQueuedJob(jobAddress, created.id, created.recipient.language, created.spec.workloadType, position) {
                    jobs.statusOf(created.id) == DownloadJobStatus.QUEUED
                }
            }
        }.onFailure {
            logger.warn("Queued job keyboard update failed: jobId={}", created.id, it)
        }
    }

    private fun deleteStatusBestEffort(chatId: Long, messageId: Int) {
        runCatching {
            telegramSender.deleteMessage(chatId, messageId)
        }.onFailure {
            logger.warn(
                "Duplicate or failed job status message deletion failed: chatId={}, messageId={}",
                chatId,
                messageId,
                it,
            )
        }
    }
}
