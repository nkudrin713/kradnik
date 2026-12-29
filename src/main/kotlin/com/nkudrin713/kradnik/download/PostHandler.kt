package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.download.video.TelegramVideoPreparer
import com.nkudrin713.kradnik.source.SourceRegistry
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

@Component
class PostHandler(
    private val source: SourceRegistry,
    private val preflight: DownloadPreflightService,
    private val videoPreparer: TelegramVideoPreparer,
) {
    suspend fun produce(request: SinglePlan, directory: Path, jobId: Long, progress: JobProgress): MediaArtifact {
        val prepared = source.preparePost(request)
        progress.update(DownloadPhase.DOWNLOADING)
        var totalBytes = 0L
        val items = prepared.post.items.mapIndexed { index, item ->
            val kind = item.kind
            // Each video conversion writes telegram-video.mp4; keep carousel positions isolated.
            val itemDirectory = Files.createDirectories(directory.resolve("item-${index + 1}"))
            val downloaded = source.downloadPostItem(request.source, prepared, index, itemDirectory)
            val file = when (kind) {
                PostMediaKind.PHOTO -> downloaded.also(preflight::validatePhoto)
                PostMediaKind.VIDEO -> videoPreparer.prepare(downloaded, itemDirectory, jobId)
            }
            totalBytes = Math.addExact(totalBytes, file.sizeBytes)
            preflight.validatePostSize(totalBytes)
            PostMedia(kind, file.file)
        }
        return MediaArtifact.Post(items, prepared.post.text)
    }
}
