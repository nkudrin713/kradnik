package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadPlan
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.platform.PlatformAvailability
import com.nkudrin713.kradnik.download.service.CreateDownloadJobCommand
import com.nkudrin713.kradnik.download.service.DownloadJobService
import com.nkudrin713.kradnik.localization.BotLanguage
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
    private val telegramSender: TelegramSender,
    private val availability: PlatformAvailability,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun start(
        telegramUserId: Long,
        telegramChatId: Long,
        telegramUpdateId: Int,
        telegramRequestMessageId: Int,
        messageAddress: MessageAddress,
        spec: DownloadPlan,
        language: BotLanguage = BotLanguage.EN,
    ) {
        availability.requireEnabled(spec.source.platform)
        val statusMessageId = when (messageAddress) {
            is MessageAddress.Chat -> telegramSender.sendStatus(
                telegramChatId,
                TelegramDownloadStatus.QUEUED,
                language,
            )

            is MessageAddress.Inline -> {
                telegramSender.editStatus(messageAddress, TelegramDownloadStatus.QUEUED, language)
                null
            }
        }
        val command = CreateDownloadJobCommand(
            telegramUserId = telegramUserId,
            telegramChatId = telegramChatId,
            telegramUpdateId = telegramUpdateId,
            telegramRequestMessageId = telegramRequestMessageId,
            spec = spec,
            telegramStatusMessageId = statusMessageId,
            telegramInlineMessageId = (messageAddress as? MessageAddress.Inline)?.inlineMessageId,
            language = language,
        )
        val created = try {
            downloadJobService.createJob(command)
        } catch (error: Exception) {
            statusMessageId?.let { deleteStatusBestEffort(telegramChatId, it) }
            throw error
        }

        if (created == null) {
            statusMessageId?.let { deleteStatusBestEffort(telegramChatId, it) }
            return
        }
        showQueuedStatus(created)
    }

    fun retryPlaylist(source: DownloadJob, telegramUserId: Long, telegramUpdateId: Int, deliveryMode: PlaylistDeliveryMode): DownloadJob? {
        availability.requireEnabled(source.spec.source.platform)
        val chatId = source.telegramChatId
        val statusMessageId = telegramSender.sendStatus(chatId, TelegramDownloadStatus.QUEUED, source.language)
        val created = try {
            downloadJobService.createRetryJob(source.requiredId(), telegramUserId, chatId, telegramUpdateId, statusMessageId, deliveryMode)
        } catch (error: Exception) {
            deleteStatusBestEffort(chatId, statusMessageId)
            throw error
        }
        if (created == null) {
            deleteStatusBestEffort(chatId, statusMessageId)
            return null
        }
        showQueuedStatus(created)
        return created
    }

    private fun showQueuedStatus(created: DownloadJob) {
        val jobAddress = created.telegramInlineMessageId
            ?.let(MessageAddress::Inline)
            ?: MessageAddress.Chat(created.telegramChatId, requireNotNull(created.telegramStatusMessageId))
        runCatching {
            downloadJobService.queuePosition(created.requiredId())?.let { position ->
                telegramSender.editQueuedJob(jobAddress, created.requiredId(), created.language, created.spec.workloadType, position) {
                    downloadJobService.isQueued(created.requiredId())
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
