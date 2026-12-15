package com.nkudrin713.kradnik.download.telegram

import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.PlaylistDelivery
import com.nkudrin713.kradnik.download.delivery.PlaylistTrack
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.telegram.TelegramInput
import com.nkudrin713.kradnik.telegram.TelegramMediaSender
import com.nkudrin713.kradnik.telegram.TelegramSendException
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class TelegramPlaylistSender(private val telegramMediaSender: TelegramMediaSender, private val properties: TelegramBotProperties) : PlaylistDelivery {
    override suspend fun checkStorage() {
        val chatId = properties.fileStorageChatId ?: throw TelegramSendException("Storage chat is not configured")
        telegramMediaSender.checkChatAccess(chatId)
    }

    override suspend fun stagePlaylistAudio(file: DownloadedFile, entry: PlaylistAudioEntry): String {
        val storageChatId = properties.fileStorageChatId ?: throw TelegramSendException(
            errorCode = null,
            description = "telegram.bot.file-storage-chat-id is not configured",
        )
        return telegramMediaSender.sendAudio(
            chatId = storageChatId,
            file = TelegramInput.Local(file.file),
            title = entry.title,
            performer = null,
            durationSeconds = entry.durationSeconds,
        )
    }

    override suspend fun sendAudioBatch(context: DeliveryContext, tracks: List<PlaylistTrack>): List<String> = telegramMediaSender.sendCachedAudioBatch(context.chatId, tracks, context.replyToMessageId)

    override fun playlistReceipt(count: Int): String = TelegramReceiptCodec.playlist(count)

    override suspend fun sendArchive(context: DeliveryContext, path: Path): String = telegramMediaSender.sendDocument(context.chatId, TelegramInput.Local(path), context.replyToMessageId)
}
