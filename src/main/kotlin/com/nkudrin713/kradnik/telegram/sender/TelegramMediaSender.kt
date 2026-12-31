package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.download.video.VideoMetadataProbe
import com.nkudrin713.kradnik.telegram.PlaylistTrack
import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.TelegramSendException
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.nkudrin713.kradnik.telegram.sendPart
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import com.pengrad.telegrambot.model.request.InputMediaAudio
import com.pengrad.telegrambot.model.request.InputMediaDocument
import com.pengrad.telegrambot.model.request.InputMediaPhoto
import com.pengrad.telegrambot.model.request.InputMediaVideo
import com.pengrad.telegrambot.model.request.ParseMode
import com.pengrad.telegrambot.model.request.ReplyParameters
import com.pengrad.telegrambot.request.EditMessageMedia
import com.pengrad.telegrambot.request.SendAudio
import com.pengrad.telegrambot.request.SendDocument
import com.pengrad.telegrambot.request.SendMediaGroup
import com.pengrad.telegrambot.request.SendMessage
import com.pengrad.telegrambot.request.SendPhoto
import com.pengrad.telegrambot.request.SendVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.util.Locale

/**
 * Sends fresh and cached media for [TelegramFileSender][com.nkudrin713.kradnik.telegram.sender.TelegramFileSender]
 * through [TelegramApiClient]. Fresh files use multipart upload in cloud mode or shared-volume file URIs in local API
 * mode; video dimensions come from [VideoMetadataProbe]. Every successful call returns the reusable Telegram file ID.
 */
@Component
class TelegramMediaSender(
    private val apiClient: TelegramApiClient,
    private val videoMetadataProbe: VideoMetadataProbe,
    private val properties: TelegramBotProperties,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    suspend fun checkChatAccess(chatId: Long) {
        apiClient.executeIo(com.pengrad.telegrambot.request.GetChat(chatId))
    }

    suspend fun sendVideo(chatId: Long, file: TelegramInput, replyToMessageId: Int? = null, caption: String? = null, keyboard: InlineKeyboardMarkup? = null): String {
        val request = file.attach(properties.sharedFiles, { SendVideo(chatId, it) }, { SendVideo(chatId, it) }).supportsStreaming(true)
        keyboard?.let(request::replyMarkup)
        caption?.let(request::caption)
        if (file is TelegramInput.Local) {
            val metadata = videoMetadataProbe.probe(file.path)
            logger.info(
                "Telegram video upload metadata: fileName={}, container={}, width={}, height={}, sar={}, dar={}, " +
                    "videoCodec={}, audioCodec={}, codecTag={}, profile={}, level={}, pixelFormat={}, " +
                    "frameRate={}, colorSpace={}, colorTransfer={}, colorPrimaries={}",
                file.path.fileName,
                metadata.containerFormat,
                metadata.width,
                metadata.height,
                metadata.sampleAspectRatio,
                metadata.displayAspectRatio,
                metadata.videoCodec,
                metadata.audioCodec,
                metadata.codecTag,
                metadata.codecProfile,
                metadata.codecLevel,
                metadata.pixelFormat,
                metadata.frameRate,
                metadata.colorSpace,
                metadata.colorTransfer,
                metadata.colorPrimaries,
            )
            request.width(metadata.width).height(metadata.height)
        }
        addReplyParameters(request, replyToMessageId)
        return apiClient.executeIo(request, uploadContext(file)).message()?.video()?.fileId
            ?: throw TelegramSendException("Telegram response does not contain video")
    }

    suspend fun editInlineVideo(inlineMessageId: String, fileId: String, caption: String? = null): String {
        apiClient.executeIo(
            EditMessageMedia(
                inlineMessageId,
                InputMediaVideo(fileId).supportsStreaming(true).apply { caption?.let { caption(it) } },
            ),
        )
        return fileId
    }

    suspend fun sendAudio(
        chatId: Long,
        file: TelegramInput,
        title: String? = null,
        performer: String? = null,
        durationSeconds: Int? = null,
        replyToMessageId: Int? = null,
        keyboard: InlineKeyboardMarkup? = null,
    ): String {
        val request = file.attach(properties.sharedFiles, { SendAudio(chatId, it) }, { SendAudio(chatId, it) })
        keyboard?.let(request::replyMarkup)
        title?.let(request::title)
        performer?.let(request::performer)
        durationSeconds?.let(request::duration)
        addReplyParameters(request, replyToMessageId)
        val audio = apiClient.executeIo(request, uploadContext(file)).message()?.audio()
            ?: throw TelegramSendException("Telegram response does not contain audio")
        return audio.fileId ?: throw TelegramSendException("Telegram audio file_id is empty")
    }

    internal suspend fun sendCachedAudioBatch(chatId: Long, chunk: List<PlaylistTrack>, replyId: Int?): List<String> {
        require(chunk.size in 1..PlaylistTrack.MAX_BATCH_SIZE)
        if (chunk.size == 1) {
            val audio = chunk.single()
            return listOf(sendAudio(chatId, TelegramInput.Stored(audio.fileId), audio.title, audio.performer, audio.durationSeconds, replyId))
        }
        val media = chunk.map { audio ->
            InputMediaAudio(audio.fileId).title(audio.title).also {
                audio.performer?.let(it::performer)
                audio.durationSeconds?.let(it::duration)
            }
        }
        val request = SendMediaGroup(chatId, *media.toTypedArray())
        addReplyParameters(request, replyId)
        val returned = apiClient.executeIo(request).messages()
            ?: throw TelegramSendException("Telegram response does not contain playlist audio")
        if (returned.size != chunk.size) throw TelegramSendException("Telegram playlist audio count does not match")
        return returned.map { message ->
            message.audio()?.fileId
                ?: throw TelegramSendException("Telegram playlist response does not contain audio")
        }
    }

    suspend fun editInlineAudio(
        inlineMessageId: String,
        fileId: String,
        title: String?,
        performer: String?,
        durationSeconds: Int?,
    ): String {
        val media = InputMediaAudio(fileId)
        title?.let(media::title)
        performer?.let(media::performer)
        durationSeconds?.let(media::duration)
        apiClient.executeIo(EditMessageMedia(inlineMessageId, media))
        return fileId
    }

    suspend fun sendDocument(chatId: Long, file: TelegramInput, replyToMessageId: Int? = null, keyboard: InlineKeyboardMarkup? = null): String {
        val request = file.attach(properties.sharedFiles, { SendDocument(chatId, it) }, { SendDocument(chatId, it) })
        keyboard?.let(request::replyMarkup)
        addReplyParameters(request, replyToMessageId)
        return apiClient.executeIo(request, uploadContext(file)).message()?.document()?.fileId()
            ?: throw TelegramSendException("Telegram response does not contain document")
    }

    suspend fun editInlineDocument(inlineMessageId: String, fileId: String): String {
        apiClient.executeIo(EditMessageMedia(inlineMessageId, InputMediaDocument(fileId)))
        return fileId
    }

    suspend fun sendPhotos(chatId: Long, files: List<TelegramInput>, replyToMessageId: Int? = null, keyboard: InlineKeyboardMarkup? = null): List<String> {
        require(files.isNotEmpty()) { "At least one photo is required" }
        return files.chunked(MAX_MEDIA_GROUP_SIZE).flatMapIndexed { index, chunk ->
            sendPart(index > 0) { sendPhotoBatch(chatId, chunk, replyToMessageId.takeIf { index == 0 }, keyboard) }
        }
    }

    private suspend fun sendPhotoBatch(chatId: Long, files: List<TelegramInput>, replyId: Int?, keyboard: InlineKeyboardMarkup?): List<String> {
        if (files.size == 1) {
            val file = files.single()
            val request = file.attach(properties.sharedFiles, { SendPhoto(chatId, it) }, { SendPhoto(chatId, it) })
            keyboard?.let(request::replyMarkup)
            addReplyParameters(request, replyId)
            return listOf(photoId(apiClient.executeIo(request, uploadContext(file)).message()))
        }
        val media = files.map { it.attach(properties.sharedFiles, ::InputMediaPhoto, ::InputMediaPhoto) }
        val request = SendMediaGroup(chatId, *media.toTypedArray())
        addReplyParameters(request, replyId)
        val messages = apiClient.executeIo(request).messages()
        if (messages == null || messages.size != files.size) throw TelegramSendException("Telegram photo count does not match the upload")
        return messages.map(::photoId)
    }

    private fun photoId(message: Message?): String = message?.photo()?.lastOrNull()?.fileId() ?: throw TelegramSendException("Telegram response does not contain photo")

    suspend fun sendMonospaceText(
        chatId: Long,
        text: String,
        replyToMessageId: Int? = null,
    ) {
        val request = SendMessage(chatId, "<code>${text.escapeHtml()}</code>")
            .parseMode(ParseMode.HTML)
        addReplyParameters(request, replyToMessageId)
        apiClient.executeIo(request)
    }

    private suspend fun uploadContext(file: TelegramInput): String? {
        if (file !is TelegramInput.Local) return null
        val bytes = withContext(Dispatchers.IO) { Files.size(file.path) }
        return "(sizeMb=${formatMegabytes(bytes)})"
    }

    private fun formatMegabytes(bytes: Long): String {
        return String.format(Locale.US, "%.2f", bytes / BYTES_IN_MEGABYTE)
    }

    private fun String.escapeHtml(): String {
        return replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }

    private fun addReplyParameters(
        request: com.pengrad.telegrambot.request.AbstractSendRequest<*>,
        replyToMessageId: Int?,
    ) {
        replyToMessageId ?: return
        request.replyParameters(
            ReplyParameters(replyToMessageId)
                .allowSendingWithoutReply(true),
        )
    }

    private fun addReplyParameters(request: SendMediaGroup, replyToMessageId: Int?) {
        replyToMessageId ?: return
        request.replyParameters(
            ReplyParameters(replyToMessageId)
                .allowSendingWithoutReply(true),
        )
    }

    internal companion object {
        private const val BYTES_IN_MEGABYTE = 1024.0 * 1024.0
        const val MAX_MEDIA_GROUP_SIZE = 10
    }
}
