package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.service.JobStore
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
class JobLifecycle(private val jobs: JobStore, private val progress: JobNotifications) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun complete(job: DownloadJob, receipt: String): Boolean {
        if (!jobs.complete(job.id, receipt)) return false
        logger.info("JOB[{}] completed", job.id)
        progress.completed(job)
        return true
    }

    fun fail(job: DownloadJob, error: Exception): Boolean {
        if (!jobs.fail(job.id, error.message ?: error.javaClass.simpleName)) return false
        progress.failed(job, (error as? DownloadFailure)?.reason)
        return true
    }

    fun isUserCancelled(job: DownloadJob): Boolean = jobs.statusOf(job.id) == DownloadJobStatus.CANCELLED_BY_USER
}
