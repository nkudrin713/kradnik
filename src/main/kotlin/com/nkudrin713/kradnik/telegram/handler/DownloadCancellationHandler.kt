package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.service.DownloadCancellation
import com.nkudrin713.kradnik.download.service.DownloadCancellationService
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.DownloadChoiceCoordinator
import com.nkudrin713.kradnik.telegram.PrepareDownloadChoiceCommand
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.TelegramUserPreferenceService
import org.springframework.stereotype.Component

@Component
class DownloadCancellationHandler(
    private val cancellationService: DownloadCancellationService,
    private val choiceCoordinator: DownloadChoiceCoordinator,
    private val telegramSender: TelegramSender,
    private val preferenceService: TelegramUserPreferenceService,
    private val messages: Messages,
) {
    fun cancel(context: CallbackContext, jobId: Long) {
        val address = context.address ?: return reject(context, MessageKey.CHOICE_MENU_INVALID)
        val job = when (val result = cancellationService.cancel(jobId, context.userId, address)) {
            is DownloadCancellation.Cancelled -> result.job
            is DownloadCancellation.AlreadyCancelled -> result.job
            DownloadCancellation.AlreadyFinished -> return reject(context, MessageKey.DOWNLOAD_ALREADY_FINISHED, showAlert = false)
            DownloadCancellation.NotOwner -> return reject(context, MessageKey.CHOICE_NOT_OWNER)
            DownloadCancellation.Invalid -> return reject(context, MessageKey.CHOICE_MENU_INVALID)
        }
        telegramSender.answerCallback(context.id)
        telegramSender.editCancelledJob(address, jobId, job.recipient.language)
    }

    fun back(context: CallbackContext, jobId: Long) {
        val address = context.address ?: return reject(context, MessageKey.CHOICE_MENU_INVALID)
        val job = cancellationService.cancelledJob(jobId, context.userId, address)
            ?: return reject(context, MessageKey.CHOICE_MENU_INVALID)
        telegramSender.answerCallback(context.id)
        choiceCoordinator.prepareAgain(
            PrepareDownloadChoiceCommand(
                telegramUserId = job.recipient.userId,
                telegramChatId = job.recipient.chatId,
                telegramUpdateId = context.updateId,
                telegramRequestMessageId = job.recipient.requestMessageId ?: (address as? MessageAddress.Chat)?.messageId ?: 0,
                url = job.spec.source.ref.originalUrl,
                language = job.recipient.language,
            ),
            address,
        )
    }

    private fun reject(context: CallbackContext, key: MessageKey, showAlert: Boolean = true) {
        val language = preferenceService.resolveLanguage(context.userId)
        telegramSender.answerCallback(context.id, messages.text(language, key), showAlert)
    }
}
