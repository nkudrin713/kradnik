package com.nkudrin713.kradnik.download.telegram

import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.MediaDelivery
import com.nkudrin713.kradnik.download.domain.AudioMetadata
import com.nkudrin713.kradnik.download.domain.MediaArtifact
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PostMedia
import com.nkudrin713.kradnik.download.domain.PostMediaKind
import com.nkudrin713.kradnik.telegram.TelegramInput
import com.nkudrin713.kradnik.telegram.TelegramMediaSender
import com.nkudrin713.kradnik.telegram.TelegramPostSender
import com.nkudrin713.kradnik.telegram.TelegramSendException
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import org.springframework.stereotype.Component

@Component
class TelegramFileSender(
    private val telegramMediaSender: TelegramMediaSender,
    private val properties: TelegramBotProperties,
    private val postSender: TelegramPostSender,
) : MediaDelivery {
    override suspend fun send(context: DeliveryContext, artifact: MediaArtifact): String {
        if (context is DeliveryContext.Chat && !context.postText.isNullOrBlank()) {
            val items = when (artifact) {
                is MediaArtifact.Video -> listOf(PostMedia(PostMediaKind.VIDEO, artifact.file))
                is MediaArtifact.Photos -> artifact.files.map { PostMedia(PostMediaKind.PHOTO, it) }
                else -> null
            }
            if (items != null) return TelegramReceiptCodec.post(postSender.send(context, items))
        }
        return when (artifact) {
            is MediaArtifact.Video -> single(context, TelegramMediaKind.VIDEO, TelegramInput.Local(artifact.file), caption = artifact.caption)

            is MediaArtifact.Audio -> single(context, TelegramMediaKind.AUDIO, TelegramInput.Local(artifact.file), artifact.metadata)

            is MediaArtifact.Document -> single(context, TelegramMediaKind.DOCUMENT, TelegramInput.Local(artifact.file))

            is MediaArtifact.Photos -> photos(context, artifact.files.map(TelegramInput::Local))

            is MediaArtifact.Post -> {
                require(context is DeliveryContext.Chat) { "Full posts are available only in direct chats" }
                TelegramReceiptCodec.post(postSender.send(context, artifact.items, artifact.text), artifact.text)
            }
        }
    }

    override suspend fun sendCached(context: DeliveryContext, type: OutputType, receipt: String): String? = try {
        sendCachedMedia(context, TelegramReceiptCodec.decode(type, receipt))
    } catch (error: TelegramSendException) {
        if (!error.isInvalidCachedFile()) throw error
        null
    }

    private suspend fun sendCachedMedia(context: DeliveryContext, media: CachedMedia): String {
        if (context is DeliveryContext.Chat && !context.postText.isNullOrBlank()) {
            val items = when {
                media is CachedMedia.Photos -> media.fileIds.map { CachedPostItem(PostMediaKind.PHOTO, it) }
                media is CachedMedia.Single && media.kind == TelegramMediaKind.VIDEO -> listOf(CachedPostItem(PostMediaKind.VIDEO, media.fileId))
                else -> null
            }
            if (items != null) return TelegramReceiptCodec.post(postSender.sendCached(context, items))
        }
        return when (media) {
            is CachedMedia.Post -> {
                require(context is DeliveryContext.Chat) { "Full posts are available only in direct chats" }
                val text = if (media.usesLegacyText) context.postText else media.text
                TelegramReceiptCodec.post(postSender.sendCached(context, media.items, text), text)
            }

            is CachedMedia.Photos -> photos(context, media.fileIds.map(TelegramInput::Stored))

            is CachedMedia.Single -> single(context, media.kind, TelegramInput.Stored(media.fileId))
        }
    }

    private suspend fun photos(context: DeliveryContext, files: List<TelegramInput>): String {
        if (context !is DeliveryContext.Chat) throw TelegramSendException("Instagram image groups are unavailable in inline mode")
        return TelegramReceiptCodec.photos(telegramMediaSender.sendPhotos(context.chatId, files, context.replyToMessageId))
    }

    private suspend fun single(context: DeliveryContext, kind: TelegramMediaKind, file: TelegramInput, metadata: AudioMetadata? = null, caption: String? = null): String {
        suspend fun sendTo(chat: DeliveryContext.Chat): String = when (kind) {
            TelegramMediaKind.VIDEO -> telegramMediaSender.sendVideo(chat.chatId, file, chat.replyToMessageId, caption)
            TelegramMediaKind.AUDIO -> telegramMediaSender.sendAudio(chat.chatId, file, metadata?.title, metadata?.performer, metadata?.durationSeconds, chat.replyToMessageId)
            TelegramMediaKind.DOCUMENT -> telegramMediaSender.sendDocument(chat.chatId, file, chat.replyToMessageId)
        }

        val inlineId = when (context) {
            is DeliveryContext.Chat -> return sendTo(context)
            is DeliveryContext.Inline -> context.inlineMessageId
        }
        val fileId = when (file) {
            is TelegramInput.Stored -> file.fileId
            is TelegramInput.Local -> sendTo(properties.storageChat())
        }
        return when (kind) {
            TelegramMediaKind.VIDEO -> telegramMediaSender.editInlineVideo(inlineId, fileId, caption)
            TelegramMediaKind.AUDIO -> telegramMediaSender.editInlineAudio(inlineId, fileId, metadata?.title, metadata?.performer, metadata?.durationSeconds)
            TelegramMediaKind.DOCUMENT -> telegramMediaSender.editInlineDocument(inlineId, fileId)
        }
    }
}

internal fun TelegramBotProperties.storageChat(): DeliveryContext.Chat = DeliveryContext.Chat(
    fileStorageChatId ?: throw TelegramSendException("telegram.bot.file-storage-chat-id is not configured"),
)
