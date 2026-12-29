package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.DownloadChoiceSelection
import com.nkudrin713.kradnik.choice.DownloadChoiceService
import com.nkudrin713.kradnik.choice.SelectDownloadChoiceCommand
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.source.PlatformDisabledException
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.sender.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.view.DownloadChoiceCallback
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/** Validates menu actions and reports the committed outcome to Telegram. */
@Component
class DownloadChoiceHandler(
    private val sessionService: DownloadChoiceService,
    private val telegramDownloadStarter: TelegramDownloadStarter,
    private val telegramSender: TelegramSender,
    private val preferenceService: TelegramUserPreferenceService,
    private val messages: Messages,
    private val choiceCoordinator: DownloadChoiceCoordinator,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun handle(context: CallbackContext, callback: DownloadChoiceCallback) {
        val fallbackLanguage = preferenceService.resolveLanguage(context.userId)
        val address = context.address
            ?: return answer(
                context.id,
                fallbackLanguage,
                MessageKey.CHOICE_MENU_INVALID,
                showAlert = true,
            )
        val selection = sessionService.select(
            SelectDownloadChoiceCommand(callback.sessionToken, callback.optionKey, context.userId, address, context.updateId),
        )

        when (selection) {
            is DownloadChoiceSelection.Cancelled -> {
                telegramSender.answerCallback(context.id)
                if (address is MessageAddress.Chat) {
                    deleteMenuBestEffort(address.chatId, address.messageId)
                } else {
                    telegramSender.editStatus(address, TelegramDownloadStatus.CANCELLED, selection.language)
                }
            }

            is DownloadChoiceSelection.Toggle -> {
                telegramSender.answerCallback(context.id)
                val session = selection.session
                telegramSender.editChoiceKeyboard(address, session.token, session.options, session.language, selection.enabled)
            }

            is DownloadChoiceSelection.Retry -> {
                try {
                    telegramSender.answerCallback(context.id)
                    choiceCoordinator.prepareAgain(
                        PrepareDownloadChoiceCommand(
                            telegramUserId = selection.session.telegramUserId,
                            telegramChatId = selection.session.telegramChatId,
                            telegramUpdateId = context.updateId,
                            telegramRequestMessageId = selection.session.telegramRequestMessageId,
                            url = selection.url,
                            language = selection.session.language,
                        ),
                        address,
                    )
                } catch (error: Exception) {
                    sessionService.releaseRetry(selection)
                    throw error
                }
            }

            is DownloadChoiceSelection.Ready -> startDownload(
                address = address,
                callbackQueryId = context.id,
                selection = selection,
            )

            is DownloadChoiceSelection.Unavailable -> answer(context.id, selection.reason, showAlert = true)

            DownloadChoiceSelection.NotOwner -> answer(
                context.id,
                fallbackLanguage,
                MessageKey.CHOICE_NOT_OWNER,
                showAlert = true,
            )

            DownloadChoiceSelection.AlreadySelected -> answer(
                context.id,
                fallbackLanguage,
                MessageKey.CHOICE_ALREADY_SELECTED,
            )

            DownloadChoiceSelection.Invalid -> answer(
                context.id,
                fallbackLanguage,
                MessageKey.CHOICE_MENU_INVALID,
                showAlert = true,
            )
        }
    }

    private fun startDownload(
        address: MessageAddress,
        callbackQueryId: String,
        selection: DownloadChoiceSelection.Ready,
    ) {
        val created = try {
            telegramDownloadStarter.start(selection, address)
        } catch (error: PlatformDisabledException) {
            answer(callbackQueryId, messages.text(selection.session.language, MessageKey.ERROR_PLATFORM_DISABLED, error.platform.displayName), showAlert = true)
            return
        }
        if (created == null) {
            answer(callbackQueryId, selection.session.language, MessageKey.CHOICE_MENU_INVALID, showAlert = true)
            return
        }

        answer(
            callbackQueryId = callbackQueryId,
            text = messages.text(
                selection.session.language,
                MessageKey.CHOICE_SELECTED,
                selection.option.label,
            ),
        )
        if (address is MessageAddress.Chat) {
            deleteMenuBestEffort(address.chatId, address.messageId)
        }
    }

    private fun answer(callbackQueryId: String, text: String, showAlert: Boolean = false) {
        telegramSender.answerCallback(callbackQueryId, text, showAlert)
    }

    private fun answer(
        callbackQueryId: String,
        language: BotLanguage,
        message: MessageKey,
        showAlert: Boolean = false,
    ) {
        answer(callbackQueryId, messages.text(language, message), showAlert)
    }

    private fun deleteMenuBestEffort(chatId: Long, messageId: Int) {
        runCatching {
            telegramSender.deleteMessage(chatId, messageId)
        }.onFailure {
            logger.warn(
                "Download choice menu deletion failed: chatId={}, messageId={}",
                chatId,
                messageId,
                it,
            )
        }
    }
}
