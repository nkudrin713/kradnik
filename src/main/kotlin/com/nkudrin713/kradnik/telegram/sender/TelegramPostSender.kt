package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.download.PostMedia
import com.nkudrin713.kradnik.download.PostMediaKind
import com.nkudrin713.kradnik.download.video.VideoMetadata
import com.nkudrin713.kradnik.download.video.VideoMetadataProbe
import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.TelegramSendException
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.nkudrin713.kradnik.telegram.sendPart
import com.pengrad.telegrambot.model.LinkPreviewOptions
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.request.InputMedia
import com.pengrad.telegrambot.model.request.InputMediaPhoto
import com.pengrad.telegrambot.model.request.InputMediaVideo
import com.pengrad.telegrambot.model.request.ReplyParameters
import com.pengrad.telegrambot.request.SendMediaGroup
import com.pengrad.telegrambot.request.SendMessage
import com.pengrad.telegrambot.request.SendPhoto
import com.pengrad.telegrambot.request.SendVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.springframework.stereotype.Component
import kotlin.time.Duration.Companion.seconds

/** Sends ordinary photo/video albums and returns ordered, typed file references for repeat delivery. */
@Component
class TelegramPostSender(
    private val api: TelegramApiClient,
    private val probe: VideoMetadataProbe,
    private val properties: TelegramBotProperties,
) {
    private data class Item(val kind: PostMediaKind, val file: TelegramInput, val metadata: VideoMetadata? = null)

    suspend fun send(context: DeliveryContext.Chat, items: List<PostMedia>, text: String? = context.postText): List<CachedPostItem> {
        validate(items.size, text)
        return sendItems(
            context,
            items.map { item ->
                Item(
                    item.kind,
                    file = TelegramInput.Local(item.file),
                    metadata = if (item.kind == PostMediaKind.VIDEO) probe.probe(item.file) else null,
                )
            },
            text,
        )
    }

    suspend fun sendCached(context: DeliveryContext.Chat, items: List<CachedPostItem>, text: String? = context.postText): List<CachedPostItem> {
        validate(items.size, text)
        return sendItems(context, items.map { Item(it.kind, TelegramInput.Stored(it.fileId)) }, text)
    }

    private fun validate(count: Int, text: String?) {
        require(count <= 20 && (count > 0 || !text.isNullOrBlank())) { "A post requires text or up to 20 items" }
    }

    private suspend fun sendItems(context: DeliveryContext.Chat, items: List<Item>, postText: String?): List<CachedPostItem> {
        val text = postText?.takeIf(String::isNotBlank)
        val returned = mutableListOf<CachedPostItem>()
        var firstMessageId: Int? = null
        // Eleven attachments need 9 + 2, so the final attachment stays in an album.
        val groups = items.chunked(if (items.size == 11) 9 else 10)
        val caption = text?.takeIf { items.isNotEmpty() && it.length + (if (groups.size > 1) 5 else 0) <= 1024 }
        for ((index, group) in groups.withIndex()) {
            if (index > 0) delay(1.seconds)
            val reply = context.replyToMessageId?.takeIf { index == 0 }?.let { ReplyParameters(it).allowSendingWithoutReply(true) }
            val groupCaption = buildString {
                if (index == 0 && caption != null) append(caption)
                if (groups.size > 1) {
                    if (isNotEmpty()) append("\n\n")
                    append("${index + 1}/${groups.size}")
                }
            }.takeIf(String::isNotEmpty)
            val messages = sendPart(index > 0) {
                if (group.size == 1) {
                    listOf(sendSingle(context, group.single(), groupCaption, reply, text == null || caption != null))
                } else {
                    val media = group.map(::media)
                    groupCaption?.let { media.first().caption(it) }
                    val request = SendMediaGroup(context.chatId, *media.toTypedArray())
                    reply?.let(request::replyParameters)
                    api.executeIo(request).messages()?.toList() ?: throw TelegramSendException("Telegram response does not contain a post album")
                }
            }
            if (messages.size != group.size) throw TelegramSendException("Telegram post media count does not match the upload")
            if (firstMessageId == null) firstMessageId = messages.first().messageId()
            returned += messages.zip(group).map { (message, item) -> fileId(message, item.kind) }
        }
        if (text != null && caption == null) {
            var start = 0
            while (start < text.length) {
                var end = minOf(start + 4096, text.length)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                val request = SendMessage(context.chatId, text.substring(start, end)).linkPreviewOptions(LinkPreviewOptions().isDisabled(true))
                if (end == text.length) context.keyboard?.let(request::replyMarkup)
                (firstMessageId ?: context.replyToMessageId)?.let { request.replyParameters(ReplyParameters(it).allowSendingWithoutReply(true)) }
                sendPart(items.isNotEmpty() || start > 0) { api.executeIo(request) }
                start = end
            }
        } else if (items.size > 1 && context.keyboard != null && context.albumNotice != null) {
            // Albums cannot carry inline buttons. A failed shortcut must never retry the delivered album.
            try {
                val request = SendMessage(context.chatId, context.albumNotice).replyMarkup(context.keyboard)
                firstMessageId?.let { request.replyParameters(ReplyParameters(it).allowSendingWithoutReply(true)) }
                api.executeIo(request)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                org.slf4j.LoggerFactory.getLogger(javaClass).warn("Album format button failed", error)
            }
        }
        return returned
    }

    private fun media(item: Item): InputMedia<*> = when (item.kind) {
        PostMediaKind.PHOTO -> item.file.attach(properties.sharedFiles, ::InputMediaPhoto, ::InputMediaPhoto)

        PostMediaKind.VIDEO -> {
            val video = item.file.attach(properties.sharedFiles, ::InputMediaVideo, ::InputMediaVideo)
            video.supportsStreaming(true)
            item.metadata?.let { metadata ->
                video.width(metadata.width).height(metadata.height)
                metadata.durationSeconds?.let(video::duration)
            }
            video
        }
    }

    private suspend fun sendSingle(context: DeliveryContext.Chat, item: Item, caption: String?, reply: ReplyParameters?, attachButton: Boolean): Message {
        val chatId = context.chatId
        val response = when (item.kind) {
            PostMediaKind.PHOTO -> {
                val request = item.file.attach(properties.sharedFiles, { SendPhoto(chatId, it) }, { SendPhoto(chatId, it) })
                if (attachButton) context.keyboard?.let(request::replyMarkup)
                caption?.let(request::caption)
                reply?.let(request::replyParameters)
                api.executeIo(request)
            }

            PostMediaKind.VIDEO -> {
                val request = item.file.attach(properties.sharedFiles, { SendVideo(chatId, it) }, { SendVideo(chatId, it) })
                request.supportsStreaming(true)
                item.metadata?.let { metadata ->
                    request.width(metadata.width).height(metadata.height)
                    metadata.durationSeconds?.let(request::duration)
                }
                if (attachButton) context.keyboard?.let(request::replyMarkup)
                caption?.let(request::caption)
                reply?.let(request::replyParameters)
                api.executeIo(request)
            }
        }
        return response.message() ?: throw TelegramSendException("Telegram response does not contain post media")
    }

    private fun fileId(message: Message, kind: PostMediaKind): CachedPostItem {
        val id = when (kind) {
            PostMediaKind.PHOTO -> message.photo()?.lastOrNull()?.fileId()
            PostMediaKind.VIDEO -> message.video()?.fileId
        } ?: throw TelegramSendException("Telegram post media does not match the upload")
        return CachedPostItem(kind, id)
    }
}
