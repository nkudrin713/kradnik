package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.DOWNLOAD_CALLBACK_PREFIX
import com.nkudrin713.kradnik.telegram.DownloadChoiceCallback
import com.nkudrin713.kradnik.telegram.DownloadChoiceCoordinator
import com.nkudrin713.kradnik.telegram.DownloadJobAction
import com.nkudrin713.kradnik.telegram.DownloadJobCallback
import com.nkudrin713.kradnik.telegram.JOB_CALLBACK_PREFIX
import com.nkudrin713.kradnik.telegram.LANGUAGE_CALLBACK_PREFIX
import com.nkudrin713.kradnik.telegram.PrepareDownloadChoiceCommand
import com.nkudrin713.kradnik.telegram.TelegramDonationSender
import com.nkudrin713.kradnik.telegram.TelegramLanguageSelector
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.UserActivity
import com.nkudrin713.kradnik.telegram.localization.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.parseLanguageCallback
import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.Update
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

/**
 * Routes updates received by [TelegramPollingService][com.nkudrin713.kradnik.telegram.TelegramPollingService] to
 * command responses, [DownloadChoiceCoordinator] for direct and guest links, or
 * [DownloadChoiceHandler] for callbacks. Pinned-service messages are removed, and unsupported text receives the short
 * link prompt without entering download preparation.
 */
@Service
class TelegramUpdateHandler(
    private val downloadChoiceCoordinator: DownloadChoiceCoordinator,
    private val downloadChoiceHandler: DownloadChoiceHandler,
    private val downloadCancellationHandler: DownloadCancellationHandler,
    private val playlistRetryHandler: PlaylistRetryHandler,
    private val telegramSender: TelegramSender,
    private val telegramDonationSender: TelegramDonationSender,
    private val languageSelector: TelegramLanguageSelector,
    private val preferenceService: TelegramUserPreferenceService,
    private val userActivity: UserActivity,
    private val messages: Messages,
    @Value($$"${telegram.donation.url:}")
    private val donationUrl: String,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Routes guest text, pinned-message notices, regular text, and callbacks to the corresponding handler.
     * Callbacks are decoded once and dispatched to a single handler.
     * Unsupported updates are ignored; handler failures propagate except for best-effort notice deletion.
     */
    fun handle(update: Update) {
        val guestMessage = update.guestMessage()
        val message = update.message()
        when {
            guestMessage?.text() != null -> {
                guestMessage.from()?.id()?.let(userActivity::record)
                handleGuestMessage(update, guestMessage)
            }

            message?.pinnedMessage() != null -> deletePinnedServiceMessageBestEffort(
                chatId = message.chat().id(),
                messageId = message.messageId(),
            )

            message?.text() != null -> {
                message.from()?.id()?.let(userActivity::record)
                handleMessage(update, message)
            }

            else -> update.callbackQuery()?.let { handleCallback(it, update.updateId()) }
        }
    }

    private fun handleCallback(query: CallbackQuery, updateId: Int) {
        val data = query.data()?.trim() ?: return
        val userId = query.from()?.id() ?: return
        userActivity.record(userId)
        fun context(): CallbackContext {
            val address = query.inlineMessageId()?.let(MessageAddress::Inline)
                ?: query.maybeInaccessibleMessage()?.let { MessageAddress.Chat(it.chat().id(), it.messageId()) }
            return CallbackContext(query.id(), userId, updateId, address)
        }

        when (data.substringBefore(':')) {
            LANGUAGE_CALLBACK_PREFIX -> parseLanguageCallback(data)?.let { languageSelector.handle(context(), it) }

            DOWNLOAD_CALLBACK_PREFIX -> DownloadChoiceCallback.parse(data)?.let { downloadChoiceHandler.handle(context(), it) }

            JOB_CALLBACK_PREFIX -> {
                val command = DownloadJobCallback.parse(data) ?: return
                when (command.action) {
                    DownloadJobAction.CANCEL -> downloadCancellationHandler.cancel(context(), command.jobId)
                    DownloadJobAction.BACK -> downloadCancellationHandler.back(context(), command.jobId)
                    DownloadJobAction.RETRY_AUDIO -> playlistRetryHandler.handle(context(), command.jobId, PlaylistDeliveryMode.AUDIO_MESSAGES)
                    DownloadJobAction.RETRY_ZIP -> playlistRetryHandler.handle(context(), command.jobId, PlaylistDeliveryMode.ZIP)
                }
            }
        }
    }

    private fun handleGuestMessage(update: Update, message: Message) {
        val guestQueryId = message.guestQueryId() ?: return
        val url = guestUrl(message.text()) ?: return
        val language = resolveLanguage(message)

        downloadChoiceCoordinator.prepare(
            PrepareDownloadChoiceCommand(
                telegramUserId = message.from().id(),
                telegramChatId = message.chat().id(),
                telegramUpdateId = update.updateId(),
                telegramRequestMessageId = message.messageId(),
                url = url,
                language = language,
                guestQueryId = guestQueryId,
            ),
        )
    }

    private fun guestUrl(text: String): String? {
        val parts = text.trim().split(Regex("\\s+"))
        if (parts.size != 2 || !parts[0].startsWith("@")) {
            return null
        }
        return parts[1].takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun handleMessage(update: Update, message: Message) {
        val text = message.text().trim()
        val chatId = message.chat().id()
        val selectedLanguage = preferenceService.selectedLanguage(message.from().id())

        if (text == "/start" && selectedLanguage == null) {
            languageSelector.show(chatId)
            return
        }
        if (text == "/language") {
            languageSelector.show(chatId)
            return
        }

        val language = selectedLanguage ?: BotLanguage.EN

        when {
            text == "/start" -> sendMessage(chatId, language, MessageKey.START_PROMPT)

            text == "/help" -> sendMessage(chatId, language, MessageKey.HELP)

            text == "/legal" -> sendMessage(chatId, language, MessageKey.LEGAL)

            text == "/donate" -> sendDonation(chatId, language)

            text.startsWith("http://") || text.startsWith("https://") ->
                prepareDownload(update, message, text, language)

            else -> sendMessage(chatId, language, MessageKey.LINK_REQUIRED)
        }
    }

    private fun sendDonation(chatId: Long, language: BotLanguage) {
        if (donationUrl.isBlank()) {
            sendMessage(chatId, language, MessageKey.DONATION_UNAVAILABLE)
        } else {
            telegramDonationSender.sendMessage(chatId, donationUrl, language)
        }
    }

    private fun prepareDownload(
        update: Update,
        message: Message,
        url: String,
        language: BotLanguage,
    ) {
        downloadChoiceCoordinator.prepare(
            PrepareDownloadChoiceCommand(
                telegramUserId = message.from().id(),
                telegramChatId = message.chat().id(),
                telegramUpdateId = update.updateId(),
                telegramRequestMessageId = message.messageId(),
                url = url,
                language = language,
            ),
        )
    }

    private fun resolveLanguage(message: Message): BotLanguage {
        return preferenceService.resolveLanguage(message.from().id())
    }

    private fun sendMessage(chatId: Long, language: BotLanguage, message: MessageKey) {
        telegramSender.sendMessage(chatId, messages.text(language, message))
    }

    private fun deletePinnedServiceMessageBestEffort(chatId: Long, messageId: Int) {
        runCatching {
            telegramSender.deleteMessage(chatId, messageId)
        }.onFailure {
            logger.warn(
                "Pinned service message deletion failed: chatId={}, messageId={}",
                chatId,
                messageId,
                it,
            )
        }
    }
}
