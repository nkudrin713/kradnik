package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.DeliveryResult
import com.nkudrin713.kradnik.download.delivery.MediaDelivery
import com.nkudrin713.kradnik.download.delivery.ResultCache
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.MediaArtifact
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.identity.ResultKeyFactory
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.single.SingleMediaDownloader
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import kotlinx.coroutines.CancellationException
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class DownloadJobProcessor(
    private val media: SingleMediaDownloader,
    private val cache: ResultCache,
    private val sender: MediaDelivery,
    private val sources: SourceRegistry,
    private val messages: Messages,
) {
    suspend fun cached(job: DownloadJob, request: SinglePlan): DeliveryResult.Single? {
        val match = if (request.outputType == OutputType.AUDIO) sources.media(request.platform).playlistAudioMatch(request) else null
        val receipt = if (match == null) {
            cache.find(request)
        } else {
            cache.findAudio(mapOf(match.sourceId to request.cacheKey), match.source)[match.sourceId]
        } ?: return null
        return deliver { sender.sendCached(DeliveryContext.fromJob(job), request.outputType, receipt) }?.let(DeliveryResult::Single)
    }

    suspend fun download(job: DownloadJob, request: SinglePlan, directory: Path, progress: JobProgress): DeliveryResult.Single {
        val artifact = media.produce(request, directory, job.id, progress)
        progress.update(DownloadPhase.UPLOADING)
        if (artifact is MediaArtifact.Video && artifact.subtitleFallback) {
            val video = artifact.copy(caption = messages.text(job.recipient.language, MessageKey.SUBTITLES_FAILED))
            return DeliveryResult.Single(deliver { sender.send(DeliveryContext.fromJob(job), video) }, "${request.cacheKey}:fallback")
        }
        val adjustedKey = (artifact as? MediaArtifact.Audio)?.quality?.let { ResultKeyFactory.adjustedAudioKey(request.cacheKey, it) }
        return DeliveryResult.Single(deliver { sender.send(DeliveryContext.fromJob(job), artifact) }, adjustedKey)
    }

    private inline fun <T> deliver(send: () -> T): T = try {
        send()
    } catch (error: CancellationException) {
        throw error
    } catch (error: InterruptedException) {
        throw error
    } catch (error: DownloadFailure) {
        throw error
    } catch (error: Exception) {
        throw DownloadFailure(DownloadFailureReason.DELIVERY_FAILED, error.message ?: error.javaClass.simpleName, error)
    }
}
