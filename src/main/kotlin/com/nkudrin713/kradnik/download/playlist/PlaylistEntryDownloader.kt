package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.download.source.SourceRequest
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

/** Preserves saved encoding parameters. The caller owns the directory, including partial output on failure. */
@Component
class PlaylistEntryDownloader(
    private val engine: SourceRegistry,
    private val limits: TelegramUploadLimits = TelegramUploadLimits(TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES),
    private val budget: PlaylistWorkspaceBudget = PlaylistWorkspaceBudget(limits),
) {
    fun cacheKey(entry: PlaylistAudioEntry, source: SourceRequest? = null): String = engine.playlistSource(entry, source).playlistItemCacheKey(entry, source)

    suspend fun download(entry: PlaylistAudioEntry, destination: Path, source: SourceRequest? = null): DownloadedFile {
        return monitorWorkspace({ budget.checkItem(destination) }) {
            val file = engine.playlistSource(entry, source).downloadPlaylistItem(entry, destination, source)
            budget.checkItem(destination)
            if (Files.size(file.file) > limits.maxUploadBytes) throw DownloadRejectedException("Playlist item exceeds size limit")
            file
        }
    }
}
