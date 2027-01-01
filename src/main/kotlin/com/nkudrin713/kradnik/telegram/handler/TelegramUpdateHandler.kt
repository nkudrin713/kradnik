package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreference
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.UserActivity
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.view.DOWNLOAD_CALLBACK_PREFIX
import com.nkudrin713.kradnik.telegram.view.DownloadChoiceCallback
import com.nkudrin713.kradnik.telegram.view.DownloadJobAction
import com.nkudrin713.kradnik.telegram.view.DownloadJobCallback
import com.nkudrin713.kradnik.telegram.view.JOB_CALLBACK_PREFIX
import com.nkudrin713.kradnik.transcription.GroupTranscriptionHandler
import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.Update
import com.pengrad.telegrambot.model.request.InlineKeyboardButton
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import org.springframework.stereotype.Service

/**
 * Routes updates received by [TelegramPollingService][com.nkudrin713.kradnik.telegram.handler.TelegramPollingService] to
 * command responses, [DownloadChoiceCoordinator] for direct and guest links, or
 * [DownloadChoiceHandler] for callbacks. Group media and administration go through
 * [GroupTranscriptionHandler]. Unrelated group messages are ignored.
 */
@Service
class TelegramUpdateHandler(
    private val downloadChoiceCoordinator: DownloadChoiceCoordinator,
    private val downloadChoiceHandler: DownloadChoiceHandler,
    private val downloadCancellationHandler: DownloadCancellationHandler,
    private val playlistRetryHandler: PlaylistRetryHandler,
    private val telegramSender: TelegramSender,
    private val languageSelector: TelegramLanguageSelector,
    private val preferenceService: TelegramUserPreferenceService,
    private val userActivity: UserActivity,
    private val messages: Messages,
    private val settings: TelegramSettingsHandler,
    private val jobs: JobStore,
    private val groups: GroupTranscriptionHandler,
) {
    /**
     * Routes guest text, regular messages, membership changes and callbacks.
     * Callbacks are decoded once and dispatched to a single handler.
     * Unsupported updates are ignored; handler failures propagate.
     */
    fun handle(update: Update) {
        val guestMessage = update.guestMessage()
        val message = update.message()
        when {
            guestMessage?.text() != null -> {
                guestMessage.from()?.id()?.let(userActivity::record)
                handleGuestMessage(update, guestMessage)
            }

            message?.text() != null -> {
                val text = groups.groupText(message) ?: return
                val user = message.from()?.id() ?: return
                userActivity.record(user)
                handleMessage(update, message, text)
            }

            message != null -> groups.incoming(message)

            update.callbackQuery() != null -> handleCallback(update.callbackQuery(), update.updateId())

            else -> update.myChatMember()?.let(groups::membership)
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
            "gt" -> groups.callback(query)

            SETTINGS_PREFIX -> settings.handle(context(), data.substringAfter(':'))

            LANGUAGE_CALLBACK_PREFIX -> parseLanguageCallback(data)?.let { languageSelector.handle(context(), it) }

            DOWNLOAD_CALLBACK_PREFIX -> DownloadChoiceCallback.parse(data)?.let { downloadChoiceHandler.handle(context(), it) }

            JOB_CALLBACK_PREFIX -> {
                val command = DownloadJobCallback.parse(data) ?: return
                when (command.action) {
                    DownloadJobAction.OTHER -> otherFormat(context(), command.jobId)
                    DownloadJobAction.CANCEL -> downloadCancellationHandler.cancel(context(), command.jobId)
                    DownloadJobAction.BACK -> downloadCancellationHandler.back(context(), command.jobId)
                    DownloadJobAction.RETRY_AUDIO -> playlistRetryHandler.handle(context(), command.jobId, PlaylistDeliveryMode.AUDIO_MESSAGES)
                    DownloadJobAction.RETRY_ZIP -> playlistRetryHandler.handle(context(), command.jobId, PlaylistDeliveryMode.ZIP)
                }
            }
        }
    }

    private fun otherFormat(context: CallbackContext, jobId: Long) {
        val user = context.userId
        val preference = preferenceService.preferences(user)
        val language = preference?.language ?: BotLanguage.EN
        val job = jobs.findById(jobId)
        val chat = (context.address as? MessageAddress.Chat)?.chatId
        if (job == null || chat != user || job.recipient.userId != user || job.recipient.chatId != chat || !job.recipient.automatic) {
            telegramSender.answerCallback(context.id, messages.text(language, MessageKey.CHOICE_MENU_INVALID), true)
            return
        }
        telegramSender.answerCallback(context.id)
        downloadChoiceCoordinator.prepare(
            PrepareDownloadChoiceCommand(
                user,
                chat,
                context.updateId,
                requireNotNull(job.recipient.requestMessageId),
                job.spec.source.ref.originalUrl,
                language,
                subtitles = preference?.subtitlesEnabled == true,
            ),
        )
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

    private fun handleMessage(update: Update, message: Message, text: String) {
        val chatId = message.chat().id()
        val userId = message.from().id()
        val preference = preferenceService.preferences(userId)
        val selectedLanguage = preference?.language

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

            text == "/settings" -> if (chatId == userId) {
                settings.show(chatId, preference ?: TelegramUserPreference(userId))
            } else {
                groups.show(chatId, selectedLanguage ?: BotLanguage.fromCode(message.from().languageCode()) ?: BotLanguage.EN)
            }

            text == "/help" -> sendMessage(chatId, language, MessageKey.HELP)

            text == "/legal" -> sendMessage(chatId, language, MessageKey.LEGAL)

            text == "/donate" -> sendDonation(chatId, language)

            text.startsWith("http://") || text.startsWith("https://") ->
                prepareDownload(update, message, text, language, preference?.takeIf { chatId == userId })

            else -> sendMessage(chatId, language, MessageKey.LINK_REQUIRED)
        }
    }

    private fun sendDonation(chatId: Long, language: BotLanguage) {
        val button = InlineKeyboardButton(messages.text(language, MessageKey.DONATION_BUTTON))
            .url("https://pay.cloudtips.ru/p/6f779a3d")
            .style("success")
        telegramSender.sendMessage(chatId, messages.text(language, MessageKey.DONATION_MESSAGE), InlineKeyboardMarkup(button))
    }

    private fun prepareDownload(
        update: Update,
        message: Message,
        url: String,
        language: BotLanguage,
        preference: TelegramUserPreference?,
    ) {
        downloadChoiceCoordinator.prepare(
            PrepareDownloadChoiceCommand(
                telegramUserId = message.from().id(),
                telegramChatId = message.chat().id(),
                telegramUpdateId = update.updateId(),
                telegramRequestMessageId = message.messageId(),
                url = url,
                language = language,
                mode = preference?.downloadMode ?: DownloadMode.ASK,
                subtitles = preference?.subtitlesEnabled == true,
            ),
        )
    }

    private fun resolveLanguage(message: Message): BotLanguage {
        return preferenceService.resolveLanguage(message.from().id())
    }

    private fun sendMessage(chatId: Long, language: BotLanguage, message: MessageKey) {
        telegramSender.sendMessage(chatId, messages.text(language, message))
    }
}
