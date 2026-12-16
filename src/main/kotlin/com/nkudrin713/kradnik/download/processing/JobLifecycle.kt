package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.delivery.DeliveryResult
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.playlist.PlaylistEmptyException
import com.nkudrin713.kradnik.download.playlist.PlaylistOperationException
import com.nkudrin713.kradnik.download.playlist.playlistSummary
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobNotifications
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.progress.PlaylistProgress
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

    fun progress(job: DownloadJob): JobProgress {
        val delivery = notifications.forJob(job)
        return object : JobProgress {
            override fun update(phase: DownloadPhase) {
                telemetry.phase(job.id, phase)
                delivery.update(phase)
            }

            override fun playlist(progress: PlaylistProgress) = delivery.playlist(progress)
        }
    }

    suspend fun isProcessing(job: DownloadJob): Boolean = jobs.statusOf(job.id) == DownloadJobStatus.PROCESSING

    fun complete(job: DownloadJob, result: DeliveryResult): Boolean {
        val adjustedKey = (result as? DeliveryResult.Single)?.adjustedKey
        if (!jobs.complete(job.id, result.receipt, adjustedKey)) return false
        logger.info("JOB[{}] completed", job.id)
        notify(job) {
            when (result) {
                is DeliveryResult.Single -> notifications.completed(job)
                is DeliveryResult.Playlist -> notifications.playlistSummary(job, sources.playlistSummary(job.playlistPlan(), result.successfulCount, result.failures))
            }
        }
        return true
    }

    fun fail(job: DownloadJob, error: Exception): Boolean {
        val recorded = try {
            jobs.fail(job.id, error.message ?: error.javaClass.simpleName)
        } catch (writeError: Exception) {
            if (writeError is CancellationException || writeError is InterruptedException || writeError.isConnectionFailure() || !writeError.isDatabaseFailure()) throw writeError
            // A rejected diagnostic must not strand a claimed job. The same state guard protects cancellation.
            logger.error("JOB[{}] could not store failure details", job.id, writeError)
            jobs.fail(job.id, "Failure details unavailable")
        }
        if (!recorded) return false
        val reason = when {
            error is PlaylistEmptyException -> DownloadFailureReason.SOURCE_FAILED
            error.isDatabaseFailure() -> DownloadFailureReason.DATABASE_FAILED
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

    private fun Exception.isDatabaseFailure(): Boolean = generateSequence<Throwable>(this) { it.cause }.any {
        it is DataAccessException || it is TransactionException || it is SQLException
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
