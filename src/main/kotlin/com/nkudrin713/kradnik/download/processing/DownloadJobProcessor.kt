package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.MediaDelivery
import com.nkudrin713.kradnik.download.delivery.ResultCache
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.single.SingleMediaHandlers
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class DownloadJobProcessor(
    private val handlers: SingleMediaHandlers,
    private val cache: ResultCache,
    private val sender: MediaDelivery,
) {
    suspend fun cached(job: DownloadJob, request: SinglePlan): String? {
        val receipt = cache.find(request.cacheKey) ?: return null
        return sender.sendCached(DeliveryContext.fromJob(job), request.outputType, receipt)
    }

    suspend fun download(job: DownloadJob, request: SinglePlan, directory: Path, progress: JobProgress): String {
        val artifact = handlers.forOutput(request.outputType).produce(request, directory, job.id, progress)
        progress.update(DownloadPhase.UPLOADING)
        return sender.send(DeliveryContext.fromJob(job), artifact)
    }
}
