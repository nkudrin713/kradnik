package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.delivery.DeliveryContext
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
import kotlinx.coroutines.CancellationException
import org.springframework.stereotype.Component
import java.nio.file.Path

data class SingleResult(val receipt: String, val adjustedKey: String? = null)

@Component
class DownloadJobProcessor(
    private val media: SingleMediaDownloader,
    private val cache: ResultCache,
    private val sender: MediaDelivery,
    private val sources: SourceRegistry,
) {
    suspend fun cached(job: DownloadJob, request: SinglePlan): SingleResult? {
        val match = if (request.outputType == OutputType.AUDIO) sources.media(request.platform).playlistAudioMatch(request) else null
        val receipt = if (match == null) {
            cache.find(request)
        } else {
            cache.findAudio(mapOf(match.sourceId to request.cacheKey), match.source)[match.sourceId]
        } ?: return null
        return deliver { sender.sendCached(DeliveryContext.fromJob(job), request.outputType, receipt) }?.let(::SingleResult)
    }

    suspend fun download(job: DownloadJob, request: SinglePlan, directory: Path, progress: JobProgress): SingleResult {
        val artifact = media.produce(request, directory, job.id, progress)
        progress.update(DownloadPhase.UPLOADING)
        val adjustedKey = (artifact as? MediaArtifact.Audio)?.quality?.let { ResultKeyFactory.adjustedAudioKey(request.cacheKey, it) }
        return SingleResult(deliver { sender.send(DeliveryContext.fromJob(job), artifact) }, adjustedKey)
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
