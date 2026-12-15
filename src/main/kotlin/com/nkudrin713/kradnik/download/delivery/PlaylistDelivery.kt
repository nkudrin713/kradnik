package com.nkudrin713.kradnik.download.delivery

import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import java.nio.file.Path

interface PlaylistDelivery {
    suspend fun checkStorage()
    suspend fun stagePlaylistAudio(file: DownloadedFile, entry: PlaylistAudioEntry): String
    suspend fun sendAudioBatch(context: DeliveryContext.Chat, tracks: List<PlaylistTrack>): List<String>
    fun playlistReceipt(count: Int): String
    suspend fun sendArchive(context: DeliveryContext.Chat, path: Path): String
}

data class PlaylistTrack(val position: Int, val fileId: String, val title: String, val performer: String? = null, val durationSeconds: Int? = null) {
    companion object {
        const val MAX_BATCH_SIZE = 10
    }
}
