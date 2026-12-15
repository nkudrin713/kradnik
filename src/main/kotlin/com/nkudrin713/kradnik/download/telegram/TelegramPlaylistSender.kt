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
        telegramMediaSender.checkChatAccess(properties.storageChat().chatId)
    }

    override suspend fun stagePlaylistAudio(file: DownloadedFile, entry: PlaylistAudioEntry): String {
        return telegramMediaSender.sendAudio(
            chatId = properties.storageChat().chatId,
            file = TelegramInput.Local(file.file),
            title = entry.title,
            performer = null,
            durationSeconds = entry.durationSeconds,
        )
    }

    override suspend fun sendAudioBatch(context: DeliveryContext.Chat, tracks: List<PlaylistTrack>): List<String> = telegramMediaSender.sendCachedAudioBatch(context.chatId, tracks, context.replyToMessageId)

    override fun playlistReceipt(count: Int): String = TelegramReceiptCodec.playlist(count)

    override suspend fun sendArchive(context: DeliveryContext.Chat, path: Path): String = telegramMediaSender.sendDocument(context.chatId, TelegramInput.Local(path), context.replyToMessageId)
}
