package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadPhase
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.playlist.AudioMessagesPlaylistWorkflow
import com.nkudrin713.kradnik.download.playlist.ZipPlaylistWorkflow
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.telegram.sender.DeliveryContext
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class PlaylistJobProcessor(
    private val telegramDelivery: AudioMessagesPlaylistWorkflow,
    private val zipDelivery: ZipPlaylistWorkflow,
) {
    suspend fun download(job: DownloadJob, request: PlaylistPlan, directory: Path, progress: JobProgress): DeliveryResult.Playlist? {
        val context = DeliveryContext.fromJob(job)
        require(context is DeliveryContext.Chat) { "Playlists require a chat destination" }
        progress.update(DownloadPhase.DOWNLOADING)
        return when (request.deliveryMode) {
            PlaylistDeliveryMode.AUDIO_MESSAGES -> telegramDelivery.run(job.claim, request, job.playlistResults, context, directory, progress)
            PlaylistDeliveryMode.ZIP -> zipDelivery.run(job.claim, request, context, directory, progress)
        }
    }
}
