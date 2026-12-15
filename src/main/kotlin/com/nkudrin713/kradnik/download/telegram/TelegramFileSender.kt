package com.nkudrin713.kradnik.download.telegram

import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.MediaDelivery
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

/**
 * Delivers typed local media through [TelegramMediaSender]. Cached delivery receives a decoded media reference;
 * persistence and cache identity stay outside this transport adapter.
 */
@Component
class TelegramFileSender(
    private val telegramMediaSender: TelegramMediaSender,
    private val properties: TelegramBotProperties,
    private val postSender: TelegramPostSender,
) : MediaDelivery {
    override suspend fun send(context: DeliveryContext, artifact: MediaArtifact): String {
        if (artifact is MediaArtifact.Post) return TelegramReceiptCodec.post(postSender.send(context, artifact.items, artifact.text), artifact.text)
        if (context.inlineMessageId == null && !context.postText.isNullOrBlank()) {
            val items = when (artifact) {
                is MediaArtifact.Video -> listOf(PostMedia(PostMediaKind.VIDEO, artifact.file))
                is MediaArtifact.Photos -> artifact.files.map { PostMedia(PostMediaKind.PHOTO, it) }
                else -> null
            }
            if (items != null) return TelegramReceiptCodec.post(postSender.send(context, items))
        }
        val inlineMessageId = context.inlineMessageId
        if (inlineMessageId != null) {
            val storageChatId = properties.fileStorageChatId ?: throw TelegramSendException(
                errorCode = null,
                description = "telegram.bot.file-storage-chat-id is not configured",
            )
            if (artifact is MediaArtifact.Photos) {
                throw TelegramSendException("Instagram image groups are unavailable in inline mode")
            }
            val fileId = sendMedia(storageChatId, null, artifact)
            return when (artifact) {
                is MediaArtifact.Video -> telegramMediaSender.editInlineVideo(inlineMessageId, fileId)

                is MediaArtifact.Audio -> telegramMediaSender.editInlineAudio(
                    inlineMessageId = inlineMessageId,
                    fileId = fileId,
                    title = artifact.metadata.title,
                    performer = artifact.metadata.performer,
                    durationSeconds = artifact.metadata.durationSeconds,
                )

                is MediaArtifact.Document -> telegramMediaSender.editInlineDocument(inlineMessageId, fileId)

                is MediaArtifact.Photos, is MediaArtifact.Post -> throw TelegramSendException("Instagram posts are unavailable in inline mode")
            }
        }

        return sendMedia(context.chatId, context.replyToMessageId, artifact)
    }

    private suspend fun sendMedia(chatId: Long, replyToMessageId: Int?, artifact: MediaArtifact): String {
        return when (artifact) {
            is MediaArtifact.Post -> error("Posts require full delivery context")

            is MediaArtifact.Video -> telegramMediaSender.sendVideo(
                chatId = chatId,
                file = TelegramInput.Local(artifact.file),
                replyToMessageId = replyToMessageId,
            )

            is MediaArtifact.Audio -> telegramMediaSender.sendAudio(
                chatId = chatId,
                file = TelegramInput.Local(artifact.file),
                title = artifact.metadata.title,
                performer = artifact.metadata.performer,
                durationSeconds = artifact.metadata.durationSeconds,
                replyToMessageId = replyToMessageId,
            )

            is MediaArtifact.Document -> telegramMediaSender.sendDocument(
                chatId = chatId,
                file = TelegramInput.Local(artifact.file),
                replyToMessageId = replyToMessageId,
            )

            is MediaArtifact.Photos -> TelegramReceiptCodec.photos(
                telegramMediaSender.sendPhotos(
                    chatId = chatId,
                    files = artifact.files.map(TelegramInput::Local),
                    replyToMessageId = replyToMessageId,
                ),
            )
        }
    }

    override suspend fun sendCached(context: DeliveryContext, type: OutputType, receipt: String): String? = try {
        sendCachedMedia(context, TelegramReceiptCodec.decode(type, receipt))
    } catch (error: TelegramSendException) {
        if (!error.isInvalidCachedFile()) throw error
        null
    }

    private suspend fun sendCachedMedia(context: DeliveryContext, media: CachedMedia): String {
        if (media is CachedMedia.Post) {
            val text = if (media.usesLegacyText) context.postText else media.text
            return TelegramReceiptCodec.post(postSender.sendCached(context, media.items, text), text)
        }
        if (context.inlineMessageId == null && !context.postText.isNullOrBlank()) {
            val items = when {
                media is CachedMedia.Photos -> media.fileIds.map { CachedPostItem(PostMediaKind.PHOTO, it) }
                media is CachedMedia.Single && media.kind == TelegramMediaKind.VIDEO -> listOf(CachedPostItem(PostMediaKind.VIDEO, media.fileId))
                else -> null
            }
            if (items != null) return TelegramReceiptCodec.post(postSender.sendCached(context, items))
        }
        val inlineId = context.inlineMessageId
        if (inlineId != null) {
            if (media is CachedMedia.Photos) throw TelegramSendException("Instagram image groups are unavailable in inline mode")
            require(media is CachedMedia.Single)
            return when (media.kind) {
                TelegramMediaKind.VIDEO -> telegramMediaSender.editInlineVideo(inlineId, media.fileId)
                TelegramMediaKind.AUDIO -> telegramMediaSender.editInlineAudio(inlineId, media.fileId, null, null, null)
                TelegramMediaKind.DOCUMENT -> telegramMediaSender.editInlineDocument(inlineId, media.fileId)
            }
        }
        return when (media) {
            is CachedMedia.Post -> error("Posts require full delivery context")

            is CachedMedia.Single -> when (media.kind) {
                TelegramMediaKind.VIDEO -> telegramMediaSender.sendVideo(context.chatId, TelegramInput.Stored(media.fileId), context.replyToMessageId)
                TelegramMediaKind.AUDIO -> telegramMediaSender.sendAudio(context.chatId, TelegramInput.Stored(media.fileId), replyToMessageId = context.replyToMessageId)
                TelegramMediaKind.DOCUMENT -> telegramMediaSender.sendDocument(context.chatId, TelegramInput.Stored(media.fileId), context.replyToMessageId)
            }

            is CachedMedia.Photos -> TelegramReceiptCodec.photos(telegramMediaSender.sendPhotos(context.chatId, media.fileIds.map(TelegramInput::Stored), context.replyToMessageId))
        }
    }
}
