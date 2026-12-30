package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.download.video.TelegramVideoPreparer
import com.nkudrin713.kradnik.download.video.timedSubtitleStage
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourceRegistry
import com.nkudrin713.kradnik.source.SourceThrottle
import com.nkudrin713.kradnik.source.limited
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class SingleMediaDownloader(
    private val sources: SourceRegistry,
    private val preflight: DownloadPreflightService,
    private val audio: AudioDownloader,
    private val videos: TelegramVideoPreparer,
    private val covers: CoverDownloader,
    private val posts: PostHandler,
    private val throttle: SourceThrottle? = null,
) {
    suspend fun produce(request: SinglePlan, directory: Path, jobId: Long, progress: JobProgress): MediaArtifact = when (request.outputType) {
        OutputType.POST -> posts.produce(request, directory, jobId, progress)

        OutputType.COVER -> {
            val thumbnail = sources.inspect(request.source).metadata.thumbnail
            progress.update(DownloadPhase.DOWNLOADING)
            require(!thumbnail.isNullOrBlank()) { "Cover is unavailable" }
            val cover = throttle.limited(request.platform) { covers.download(thumbnail, directory) }
            preflight.validateFile(cover)
            MediaArtifact.Document(cover.file)
        }

        OutputType.AUDIO -> withPrepared(request, progress) { plan, prepared ->
            val file = audio.downloadSingle(plan, prepared, directory)
            val metadata = prepared.metadata
            MediaArtifact.Audio(
                file.file,
                AudioMetadata(
                    metadata.track ?: metadata.title ?: "Audio",
                    metadata.artist ?: metadata.uploader ?: metadata.channel ?: "Unknown",
                    metadata.duration?.toInt(),
                ),
                quality = plan.source.audioQuality,
            )
        }

        OutputType.VIDEO -> withPrepared(request, progress) { plan, prepared ->
            val raw = if (plan.subtitles) {
                timedSubtitleStage(jobId, "download") { sources.download(plan, prepared, directory) }
            } else {
                sources.download(plan, prepared, directory)
            }
            val subtitled = if (plan.subtitles) {
                videos.withSubtitles(raw, directory, jobId, plan, prepared.metadata) { language, workspace ->
                    throttle.limited(plan.platform) { sources.media(plan.platform).captions(plan, language, workspace) }
                }
            } else {
                null
            }
            val video = subtitled ?: videos.prepare(raw, directory, jobId)
            preflight.validateFile(video)
            MediaArtifact.Video(video.file, subtitleFallback = plan.subtitles && subtitled == null)
        }

        // Saved photo groups have a per-photo limit, not a single aggregate upload limit.
        OutputType.IMAGES -> withPrepared(request, progress) { plan, prepared ->
            MediaArtifact.Photos(sources.download(plan, prepared, directory).files)
        }
    }

    private suspend inline fun withPrepared(request: SinglePlan, progress: JobProgress, download: (SinglePlan, PreparedSource) -> MediaArtifact): MediaArtifact {
        val prepared = sources.prepare(request)
        val allowed = preflight.requireAllowed(request, prepared.metadata)
        progress.update(DownloadPhase.DOWNLOADING)
        return download(allowed, prepared)
    }
}
