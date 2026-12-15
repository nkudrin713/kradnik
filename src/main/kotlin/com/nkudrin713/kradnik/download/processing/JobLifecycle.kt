package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.delivery.PlaylistDeliveryResult
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.playlist.PlaylistEmptyException
import com.nkudrin713.kradnik.download.playlist.PlaylistOperationException
import com.nkudrin713.kradnik.download.playlist.playlistSummary
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.observability.RuntimeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import kotlin.time.Duration.Companion.seconds

@Component
class JobLifecycle(private val jobs: JobStore, private val notifications: JobNotifications, private val sources: SourceRegistry, private val telemetry: BotTelemetry = BotTelemetry.NONE) {
    private val logger = LoggerFactory.getLogger(javaClass)

    suspend fun isProcessing(job: DownloadJob): Boolean = jobs.statusOf(job.id) == DownloadJobStatus.PROCESSING

    fun complete(job: DownloadJob, receipt: String, summary: PlaylistDeliveryResult? = null, adjustedKey: String? = null): Boolean {
        if (!jobs.complete(job.id, receipt, adjustedKey)) return false
        logger.info("JOB[{}] completed", job.id)
        notify(job) {
            if (summary == null) notifications.completed(job) else notifications.playlistSummary(job, sources.playlistSummary(job.playlistPlan(), summary.successfulCount, summary.failures))
        }
        return true
    }

    fun fail(job: DownloadJob, error: Exception): Boolean {
        if (!jobs.fail(job.id, error.message ?: error.javaClass.simpleName)) return false
        val reason = when {
            error is PlaylistEmptyException -> DownloadFailureReason.SOURCE_FAILED
            generateSequence<Throwable>(error) { it.cause }.any { it is DataAccessException || it is TransactionException || it is SQLException } -> DownloadFailureReason.DATABASE_FAILED
            else -> (error as? DownloadFailure)?.reason
        }
        telemetry.error(RuntimeError.forJob(reason))
        notify(job) {
            if (error is PlaylistEmptyException) {
                notifications.playlistSummary(job, sources.playlistSummary(job.playlistPlan(), 0, error.failures))
            } else {
                notifications.failed(job, reason, (error as? PlaylistOperationException)?.retryCount ?: 0)
            }
        }
        return true
    }

    /** Only the final state transition may be replayed. The download and delivery have already ended. */
    suspend fun record(job: DownloadJob, transition: suspend () -> Boolean) {
        try {
            transition()
            return
        } catch (error: Exception) {
            if (!error.isConnectionFailure()) throw error
            logger.warn("JOB[{}] waiting for database recovery before recording result", job.id, error)
        }

        while (true) {
            delay(5.seconds)
            try {
                if (jobs.statusOf(job.id) == DownloadJobStatus.PROCESSING) transition()
                return
            } catch (error: Exception) {
                if (!error.isConnectionFailure()) throw error
            }
        }
    }

    private fun Exception.isConnectionFailure(): Boolean {
        if (this is CancellationException || this is InterruptedException) return false
        return generateSequence<Throwable>(this) { it.cause }.any {
            it is DataAccessResourceFailureException || it is TransientDataAccessResourceException ||
                it is SQLTransientConnectionException || (it is SQLException && it.sqlState?.startsWith("08") == true)
        }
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
