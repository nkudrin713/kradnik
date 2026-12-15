package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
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
    private val progress: JobProgressFactory,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    suspend fun process(job: DownloadJob) {
        try {
            if (!lifecycle.isProcessing(job)) return
            val finish = deliver(job) ?: return
            lifecycle.record(job, finish)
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

    private suspend fun deliver(job: DownloadJob): (suspend () -> Boolean)? {
        val directory = lazy { cleaner.create(job.id) }
        try {
            return when (val plan = job.spec) {
                is SinglePlan -> {
                    val result = single.cached(job, plan) ?: single.download(job, plan, directory.value, progress.forJob(job))
                    suspend { lifecycle.complete(job, result.receipt, adjustedKey = result.adjustedKey) }
                }

                is PlaylistPlan -> {
                    val result = playlist.download(job, plan, directory.value, progress.forJob(job)) ?: return null
                    suspend { lifecycle.complete(job, result.receipt, result) }
                }
            }
        } finally {
            if (directory.isInitialized()) cleaner.deleteRecursively(directory.value)
        }
    }
}
