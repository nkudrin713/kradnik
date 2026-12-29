package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.telegram.PlaylistTrack
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class TelegramPlaylistSender(private val telegramMediaSender: TelegramMediaSender, private val properties: TelegramBotProperties) {
    suspend fun checkStorage() {
        telegramMediaSender.checkChatAccess(properties.storageChat().chatId)
    }

    suspend fun stagePlaylistAudio(file: DownloadedFile, entry: PlaylistAudioEntry): String {
        return telegramMediaSender.sendAudio(
            chatId = properties.storageChat().chatId,
            file = TelegramInput.Local(file.file),
            title = entry.title,
            performer = null,
            durationSeconds = entry.durationSeconds,
        )
    }

    suspend fun sendAudioBatch(context: DeliveryContext.Chat, tracks: List<PlaylistTrack>): List<String> = telegramMediaSender.sendCachedAudioBatch(context.chatId, tracks, context.replyToMessageId)

    fun playlistReceipt(count: Int): String = TelegramReceiptCodec.playlist(count)

    suspend fun sendArchive(context: DeliveryContext.Chat, path: Path): String = telegramMediaSender.sendDocument(context.chatId, TelegramInput.Local(path), context.replyToMessageId)
}
