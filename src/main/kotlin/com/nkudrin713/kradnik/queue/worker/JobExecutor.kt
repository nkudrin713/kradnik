package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadRejectedException
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
class JobExecutor(
    private val single: DownloadJobProcessor,
    private val playlist: PlaylistJobProcessor,
    private val lifecycle: JobLifecycle,
    private val cleaner: WorkDirCleaner,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    suspend fun process(job: DownloadJob) {
        try {
            if (!lifecycle.isProcessing(job)) return
            val result = deliver(job) ?: return
            lifecycle.record(job) { lifecycle.complete(job, result) }
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (lifecycle.isUserCancelled(job)) return
            throw error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: Exception) {
            if (error !is DownloadRejectedException) logger.error("JOB[{}] failed", job.id, error)
            lifecycle.record(job) { lifecycle.fail(job, error) }
        }
    }

    private suspend fun deliver(job: DownloadJob): DeliveryResult? {
        val directory = lazy { cleaner.create(job.id, job.claim.token) }
        try {
            return when (val plan = job.spec) {
                is SinglePlan -> single.cached(job, plan) ?: single.download(job, plan, directory.value, lifecycle.progress(job))
                is PlaylistPlan -> playlist.download(job, plan, directory.value, lifecycle.progress(job))
            }
        } finally {
            if (directory.isInitialized()) cleaner.deleteRecursively(directory.value)
        }
    }
}
