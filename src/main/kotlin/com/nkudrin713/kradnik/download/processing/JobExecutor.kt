package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import kotlinx.coroutines.CancellationException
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
        val directory = lazy { cleaner.create(job.id) }
        try {
            if (!lifecycle.isProcessing(job)) return
            when (val plan = job.spec) {
                is SinglePlan -> {
                    val receipt = single.cached(job, plan) ?: single.download(job, plan, directory.value, progress.forJob(job))
                    lifecycle.complete(job, receipt)
                }

                is PlaylistPlan -> {
                    val result = playlist.download(job, plan, directory.value, progress.forJob(job)) ?: return
                    lifecycle.complete(job, result.receipt, result)
                }
            }
        } catch (error: CancellationException) {
            if (lifecycle.isUserCancelled(job)) return
            throw error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: Exception) {
            if (error !is DownloadRejectedException) logger.error("JOB[{}] failed", job.id, error)
            lifecycle.fail(job, error)
        } finally {
            if (directory.isInitialized()) cleaner.deleteRecursively(directory.value)
        }
    }
}
