package com.nkudrin713.kradnik.download.single

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.audio.AudioDownloader
import com.nkudrin713.kradnik.download.domain.AudioMetadata
import com.nkudrin713.kradnik.download.domain.MediaArtifact
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.limit.DownloadPreflightService
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobProgress
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class AudioHandler(private val engine: SourceRegistry, private val preflight: DownloadPreflightService, private val audioDownloader: AudioDownloader) : SingleMediaHandler {
    override suspend fun produce(request: SinglePlan, directory: Path, jobId: Long, progress: JobProgress): MediaArtifact {
        val prepared = engine.prepare(request)
        val allowed = preflight.requireAllowed(request, prepared.metadata)
        progress.update(DownloadPhase.DOWNLOADING)
        val audio = audioDownloader.downloadSingle(allowed, prepared, directory)
        val metadata = prepared.metadata
        return MediaArtifact.Audio(
            audio.file,
            AudioMetadata(
                metadata.track ?: metadata.title ?: "Audio",
                metadata.artist ?: metadata.uploader ?: metadata.channel ?: "Unknown",
                metadata.duration?.toInt(),
            ),
            quality = allowed.source.audioQuality,
        )
    }
}
