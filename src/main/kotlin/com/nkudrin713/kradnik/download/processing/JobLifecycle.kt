package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.delivery.PlaylistDeliveryResult
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.service.JobStore
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
class JobLifecycle(private val jobs: JobStore, private val progress: JobNotifications) {
    private val logger = LoggerFactory.getLogger(javaClass)

    suspend fun isProcessing(job: DownloadJob): Boolean = jobs.statusOf(job.id) == DownloadJobStatus.PROCESSING

    fun complete(job: DownloadJob, receipt: String, summary: PlaylistDeliveryResult? = null): Boolean {
        if (!jobs.complete(job.id, receipt)) return false
        logger.info("JOB[{}] completed", job.id)
        notify(job) {
            if (summary == null) progress.completed(job) else progress.playlistSummary(job, summary)
        }
        return true
    }

    fun fail(job: DownloadJob, error: Exception): Boolean {
        if (!jobs.fail(job.id, error.message ?: error.javaClass.simpleName)) return false
        notify(job) { progress.failed(job, (error as? DownloadFailure)?.reason) }
        if (job.spec is PlaylistPlan) notify(job) { progress.playlistFailure(job, error) }
        return true
    }

    private fun notify(job: DownloadJob, action: () -> Unit) {
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: Exception) {
            logger.warn("JOB[{}] final notification failed", job.id, error)
        }
    }

    fun isUserCancelled(job: DownloadJob): Boolean = jobs.statusOf(job.id) == DownloadJobStatus.CANCELLED_BY_USER
}
