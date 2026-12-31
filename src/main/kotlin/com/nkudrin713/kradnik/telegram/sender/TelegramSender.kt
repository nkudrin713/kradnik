package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.choice.DownloadChoiceMediaInfo
import com.nkudrin713.kradnik.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.choice.DownloadChoicePlan
import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.queue.worker.openSession
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.TelegramSendException
import com.nkudrin713.kradnik.telegram.TelegramSendFailureKind
import com.nkudrin713.kradnik.telegram.view.TelegramDownloadChoiceView
import com.nkudrin713.kradnik.telegram.view.TelegramDownloadJobView
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import com.pengrad.telegrambot.model.request.InlineQueryResultArticle
import com.pengrad.telegrambot.model.request.ParseMode
import com.pengrad.telegrambot.model.request.ReplyParameters
import com.pengrad.telegrambot.request.AnswerCallbackQuery
import com.pengrad.telegrambot.request.AnswerGuestQuery
import com.pengrad.telegrambot.request.DeleteMessage
import com.pengrad.telegrambot.request.EditMessageReplyMarkup
import com.pengrad.telegrambot.request.EditMessageText
import com.pengrad.telegrambot.request.SendMessage
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class TelegramSender(
    private val apiClient: TelegramApiClient,
    private val downloadChoiceView: TelegramDownloadChoiceView,
    private val downloadJobView: TelegramDownloadJobView,
    private val messages: Messages,
    private val environment: org.springframework.core.env.Environment? = null,
) {
    private val jobStatusLocks = Array(64) { Any() }

    // Keep HTTP outside database transactions. Closing the dedicated session releases its lock.
    private fun withStatusLock(jobId: Long, action: () -> Unit) {
        if (environment == null || environment.getProperty("kradnik.role", "ALL") == "ALL") {
            synchronized(jobStatusLocks[Math.floorMod(jobId, jobStatusLocks.size.toLong()).toInt()]) { action() }
            return
        }
        environment.openSession().use { session ->
            session.prepareStatement("SELECT pg_advisory_lock(?)").use {
                it.setLong(1, Long.MIN_VALUE + jobId)
                it.execute()
            }
            action()
        }
    }

    fun editPlaylistProgress(address: MessageAddress, text: String, jobId: Long, language: BotLanguage, isProcessing: () -> Boolean) {
        withStatusLock(jobId) {
            if (isProcessing()) editText(address, text, downloadJobView.cancelKeyboard(jobId, language))
        }
    }

    fun sendHtmlMessage(chatId: Long, html: String) {
        apiClient.execute(SendMessage(chatId, html).parseMode(ParseMode.HTML))
    }

    fun sendPlaylistReport(chatId: Long, html: String, jobId: Long, language: BotLanguage, retryCount: Int, includeZip: Boolean) {
        apiClient.execute(
            SendMessage(chatId, html)
                .parseMode(ParseMode.HTML)
                .replyMarkup(downloadJobView.retryKeyboard(jobId, language, retryCount, includeZip)),
        )
    }

    fun sendMessage(
        chatId: Long,
        text: String,
        keyboard: InlineKeyboardMarkup? = null,
    ) {
        sendText(chatId, text, keyboard)
    }

    fun sendStatus(
        chatId: Long,
        status: TelegramDownloadStatus,
        language: BotLanguage = BotLanguage.EN,
        replyToMessageId: Int? = null,
    ): Int {
        return sendText(
            chatId = chatId,
            text = messages.text(language, status.message),
            replyToMessageId = replyToMessageId,
        )
    }

    fun answerGuestMessage(
        guestQueryId: String,
        text: String,
        language: BotLanguage = BotLanguage.EN,
    ): MessageAddress.Inline {
        val result = InlineQueryResultArticle(
            "download",
            messages.text(language, MessageKey.BOT_NAME),
            text,
        )
        val response = apiClient.execute(AnswerGuestQuery(guestQueryId, result))
        val inlineMessageId = response.result?.inlineMessageId
            ?.takeIf(String::isNotBlank)
            ?: throw TelegramSendException("Telegram response does not contain inline message ID")
        return MessageAddress.Inline(inlineMessageId)
    }

    fun editStatus(
        address: MessageAddress,
        status: TelegramDownloadStatus,
        language: BotLanguage = BotLanguage.EN,
    ) {
        editText(address, messages.text(language, status.message), EMPTY_KEYBOARD)
    }

    fun editJobStatus(
        address: MessageAddress,
        status: TelegramDownloadStatus,
        jobId: Long,
        language: BotLanguage = BotLanguage.EN,
    ) {
        withStatusLock(jobId) {
            editText(address, messages.text(language, status.message), downloadJobView.cancelKeyboard(jobId, language))
        }
    }

    fun editFailure(address: MessageAddress, text: String, retryToken: UUID?, language: BotLanguage, jobId: Long? = null, automatic: Boolean = false) {
        val publish = { editText(address, text, retryToken?.let { downloadJobView.repeatKeyboard(it, language, jobId.takeIf { automatic }) } ?: EMPTY_KEYBOARD) }
        if (jobId == null) {
            publish()
        } else {
            withStatusLock(jobId) { publish() }
        }
    }

    fun editQueuedJob(
        address: MessageAddress,
        jobId: Long,
        language: BotLanguage,
        workloadType: DownloadWorkloadType,
        position: Long,
        isQueued: () -> Boolean,
    ) {
        withStatusLock(jobId) {
            if (!isQueued()) return@withStatusLock
            val positionMessage = when (workloadType) {
                DownloadWorkloadType.SINGLE -> MessageKey.STATUS_QUEUE_POSITION_SINGLE
                DownloadWorkloadType.PLAYLIST_AUDIO -> MessageKey.STATUS_QUEUE_POSITION_PLAYLIST
            }
            val text = messages.text(language, positionMessage, position)
            try {
                editText(address, text, downloadJobView.queueKeyboard(jobId, language))
            } catch (error: TelegramSendException) {
                if (error.kind != TelegramSendFailureKind.MESSAGE_NOT_MODIFIED) throw error
            }
        }
    }

    fun editCancelledJob(
        address: MessageAddress,
        jobId: Long,
        language: BotLanguage = BotLanguage.EN,
    ) {
        withStatusLock(jobId) {
            editText(
                address,
                messages.text(language, MessageKey.STATUS_CANCELLED_BY_USER),
                downloadJobView.backKeyboard(jobId, language),
            )
        }
    }

    fun editChoiceKeyboard(address: MessageAddress, token: UUID, options: List<DownloadChoiceOptionSnapshot>, language: BotLanguage, subtitles: Boolean) {
        val request = when (address) {
            is MessageAddress.Chat -> EditMessageReplyMarkup(address.chatId, address.messageId)
            is MessageAddress.Inline -> EditMessageReplyMarkup(address.inlineMessageId)
        }
        apiClient.execute(request.replyMarkup(downloadChoiceView.keyboard(token, options, language, subtitles)))
    }

    fun sendDownloadChoice(chatId: Long, replyTo: Int, token: UUID, plan: DownloadChoicePlan, language: BotLanguage, subtitles: Boolean = false): Int = sendText(
        chatId,
        downloadChoiceView.text(plan.mediaInfo, language),
        downloadChoiceView.keyboard(token, plan.options, language, subtitles),
        replyTo,
        ParseMode.HTML,
    )

    fun editDownloadChoice(
        address: MessageAddress,
        sessionToken: UUID,
        mediaInfo: DownloadChoiceMediaInfo,
        options: List<DownloadChoiceOptionSnapshot>,
        language: BotLanguage = BotLanguage.EN,
        subtitles: Boolean = false,
        fallback: Boolean = false,
    ) {
        val notice = if (fallback) messages.text(language, MessageKey.SETTINGS_FALLBACK) + "\n\n" else ""
        editText(
            address = address,
            text = notice + downloadChoiceView.text(mediaInfo, language),
            keyboard = downloadChoiceView.keyboard(sessionToken, options, language, subtitles),
            parseMode = ParseMode.HTML,
        )
    }

    fun editMessage(
        address: MessageAddress,
        text: String,
        keyboard: InlineKeyboardMarkup? = null,
    ) {
        editText(address, text, keyboard)
    }

    fun editFinalMessage(address: MessageAddress, text: String, html: Boolean = false) {
        editText(address, text, EMPTY_KEYBOARD, if (html) ParseMode.HTML else null)
    }

    fun editPlaylistReport(address: MessageAddress, html: String, jobId: Long, language: BotLanguage, retryCount: Int, includeZip: Boolean, repeatToken: UUID? = null) {
        withStatusLock(jobId) { editText(address, html, downloadJobView.retryKeyboard(jobId, language, retryCount, includeZip, repeatToken), ParseMode.HTML) }
    }

    fun answerCallback(
        callbackQueryId: String,
        text: String? = null,
        showAlert: Boolean = false,
    ) {
        val request = AnswerCallbackQuery(callbackQueryId)
        text?.let(request::text)
        if (showAlert) {
            request.showAlert(true)
        }
        try {
            apiClient.execute(request)
        } catch (error: TelegramSendException) {
            if (error.kind != TelegramSendFailureKind.EXPIRED_CALLBACK) throw error
        }
    }

    fun deleteMessage(chatId: Long, messageId: Int) {
        apiClient.execute(DeleteMessage(chatId, messageId))
    }

    private fun sendText(
        chatId: Long,
        text: String,
        keyboard: InlineKeyboardMarkup? = null,
        replyToMessageId: Int? = null,
        parseMode: ParseMode? = null,
    ): Int {
        val request = SendMessage(chatId, text)
        parseMode?.let(request::parseMode)
        keyboard?.let(request::replyMarkup)
        replyToMessageId?.let { request.replyParameters(ReplyParameters(it).allowSendingWithoutReply(true)) }
        val response = apiClient.execute(request)
        return response.message()?.messageId()
            ?: throw TelegramSendException("Telegram response does not contain message")
    }

    private fun editText(
        address: MessageAddress,
        text: String,
        keyboard: InlineKeyboardMarkup? = null,
        parseMode: ParseMode? = null,
    ) {
        val request = when (address) {
            is MessageAddress.Chat -> EditMessageText(address.chatId, address.messageId, text)
            is MessageAddress.Inline -> EditMessageText(address.inlineMessageId, text)
        }
        keyboard?.let(request::replyMarkup)
        parseMode?.let(request::parseMode)
        apiClient.execute(request)
    }

    private companion object {
        val EMPTY_KEYBOARD = InlineKeyboardMarkup()
    }
}

enum class TelegramDownloadStatus(val message: MessageKey) {
    ANALYZING(MessageKey.STATUS_ANALYZING),
    QUEUED(MessageKey.STATUS_QUEUED),
    DOWNLOADING(MessageKey.STATUS_DOWNLOADING),
    PACKING(MessageKey.STATUS_PACKING),
    UPLOADING(MessageKey.STATUS_UPLOADING),
    CANCELLED(MessageKey.STATUS_CANCELLED_BY_USER),
}
