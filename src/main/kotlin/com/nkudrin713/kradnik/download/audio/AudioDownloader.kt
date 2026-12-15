package com.nkudrin713.kradnik.download.audio

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.download.playlist.PlaylistWorkspaceBudget
import com.nkudrin713.kradnik.download.playlist.monitorWorkspace
import com.nkudrin713.kradnik.download.source.PreparedSource
import com.nkudrin713.kradnik.download.source.SourceRequest
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

/** Preserves saved encoding parameters. The caller owns the directory, including partial output on failure. */
@Component
class AudioDownloader(
    private val engine: SourceRegistry,
    private val limits: TelegramUploadLimits = TelegramUploadLimits(TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES),
    private val budget: PlaylistWorkspaceBudget = PlaylistWorkspaceBudget(limits),
) {
    suspend fun downloadSingle(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile {
        val file = engine.download(plan, prepared, directory)
        if (!limits.allows(file.sizeBytes)) throw DownloadRejectedException("File exceeds Telegram upload limit")
        return checked(file, "File exceeds Telegram upload limit")
    }

    fun cacheKey(entry: PlaylistAudioEntry, source: SourceRequest): String? = engine.playlistSource(source.ref.platform).playlistItemCacheKey(entry, source)

    suspend fun download(entry: PlaylistAudioEntry, destination: Path, source: SourceRequest): DownloadedFile {
        return monitorWorkspace({ budget.checkItem(destination) }) {
            val file = engine.playlistSource(source.ref.platform).downloadPlaylistItem(entry, destination, source)
            budget.checkItem(destination)
            checked(file, "Playlist item exceeds size limit")
        }
    }

    private fun checked(file: DownloadedFile, message: String): DownloadedFile {
        val size = Files.size(file.file)
        if (!limits.allows(size)) throw DownloadRejectedException(message)
        return file.copy(sizeBytes = size)
    }
}
