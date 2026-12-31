package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadPhase
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.MediaArtifact
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.ResultKeyFactory
import com.nkudrin713.kradnik.download.SingleMediaDownloader
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.source.SourceRegistry
import com.nkudrin713.kradnik.telegram.sender.DeliveryContext
import com.nkudrin713.kradnik.telegram.sender.TelegramFileSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class DownloadJobProcessor(
    private val media: SingleMediaDownloader,
    private val cache: JobStore,
    private val sender: TelegramFileSender,
    private val sources: SourceRegistry,
    private val messages: Messages,
) {
    suspend fun cached(job: DownloadJob, request: SinglePlan): DeliveryResult.Single? {
        val match = if (request.outputType == OutputType.AUDIO) sources.media(request.platform).playlistAudioMatch(request) else null
        val receipt = withContext(Dispatchers.IO) {
            if (match == null) {
                cache.find(request)
            } else {
                cache.findAudio(mapOf(match.sourceId to request.cacheKey), match.source)[match.sourceId]
            }
        } ?: return null
        return deliver { sender.sendCached(DeliveryContext.fromJob(job, messages), request.outputType, receipt) }?.let(DeliveryResult::Single)
    }

    suspend fun download(job: DownloadJob, request: SinglePlan, directory: Path, progress: JobProgress): DeliveryResult.Single {
        val artifact = media.produce(request, directory, job.id, progress)
        progress.update(DownloadPhase.UPLOADING)
        if (artifact is MediaArtifact.Video && artifact.subtitleFallback) {
            val video = artifact.copy(caption = messages.text(job.recipient.language, MessageKey.SUBTITLES_FAILED))
            return DeliveryResult.Single(deliver { sender.send(DeliveryContext.fromJob(job, messages), video) }, ResultKeyFactory.subtitleFallback(request.cacheKey))
        }
        val adjustedKey = (artifact as? MediaArtifact.Audio)?.quality?.let { ResultKeyFactory.adjustedAudioKey(request.cacheKey, it) }
        return DeliveryResult.Single(deliver { sender.send(DeliveryContext.fromJob(job, messages), artifact) }, adjustedKey)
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
