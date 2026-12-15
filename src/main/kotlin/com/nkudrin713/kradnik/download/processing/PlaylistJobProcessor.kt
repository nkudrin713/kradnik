package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.PlaylistDeliveryResult
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.playlist.AudioMessagesPlaylistWorkflow
import com.nkudrin713.kradnik.download.playlist.ZipPlaylistWorkflow
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobProgress
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class PlaylistJobProcessor(
    private val telegramDelivery: AudioMessagesPlaylistWorkflow,
    private val zipDelivery: ZipPlaylistWorkflow,
) {
    suspend fun download(job: DownloadJob, request: PlaylistPlan, directory: Path, progress: JobProgress): PlaylistDeliveryResult? {
        val context = DeliveryContext.fromJob(job)
        require(context is DeliveryContext.Chat) { "Playlists require a chat destination" }
        progress.update(DownloadPhase.DOWNLOADING)
        return when (request.deliveryMode) {
            PlaylistDeliveryMode.AUDIO_MESSAGES -> telegramDelivery.run(job.id, request, job.playlistResults, context, directory, progress)
            PlaylistDeliveryMode.ZIP -> zipDelivery.run(job.id, request, context, directory, progress)
        }
    }
}
