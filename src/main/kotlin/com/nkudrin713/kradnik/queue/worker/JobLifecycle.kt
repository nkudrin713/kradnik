package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadPhase
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.PlaylistProgress
import com.nkudrin713.kradnik.download.playlist.PlaylistEmptyException
import com.nkudrin713.kradnik.download.playlist.PlaylistOperationException
import com.nkudrin713.kradnik.download.playlist.playlistSummary
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.observability.RuntimeError
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.queue.isConnectionFailure
import com.nkudrin713.kradnik.queue.retryJobDatabaseOperation
import com.nkudrin713.kradnik.source.SourceRegistry
import com.nkudrin713.kradnik.telegram.sender.TelegramJobProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import java.sql.SQLException
import kotlin.time.Duration.Companion.seconds

@Component
class JobLifecycle(private val jobs: JobStore, private val notifications: TelegramJobProgress, private val sources: SourceRegistry, private val telemetry: BotTelemetry = BotTelemetry.NONE) {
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

    suspend fun isProcessing(job: DownloadJob): Boolean = retryJobDatabaseOperation {
        if (job.claim.token != null) jobs.owns(job.claim) else jobs.statusOf(job.id) == DownloadJobStatus.PROCESSING
    }

    suspend fun complete(job: DownloadJob, result: DeliveryResult): Boolean {
        val adjustedKey = (result as? DeliveryResult.Single)?.adjustedKey
        if (!retryJobDatabaseOperation { jobs.complete(job.claim, result.receipt, adjustedKey) }) return false
        logger.info("JOB[{}] completed", job.id)
        notify(job) {
            when (result) {
                is DeliveryResult.Single -> notifications.completed(job)
                is DeliveryResult.Playlist -> notifications.playlistSummary(job, sources.playlistSummary(job.playlistPlan(), result.successfulCount, result.failures))
            }
        }
        return true
    }

    suspend fun fail(job: DownloadJob, error: Exception): Boolean {
        val recorded = try {
            retryJobDatabaseOperation { jobs.fail(job.claim, error.message ?: error.javaClass.simpleName) }
        } catch (writeError: Exception) {
            if (writeError is CancellationException || writeError is InterruptedException || writeError.isConnectionFailure() || !writeError.isDatabaseFailure()) throw writeError
            // A rejected diagnostic must not strand a claimed job. The same state guard protects cancellation.
            logger.error("JOB[{}] could not store failure details", job.id, writeError)
            withContext(Dispatchers.IO) { jobs.fail(job.claim, "Failure details unavailable") }
        }
        if (!recorded) return false
        val reason = when {
            error is PlaylistEmptyException -> DownloadFailureReason.SOURCE_FAILED
            error.isDatabaseFailure() -> DownloadFailureReason.DATABASE_FAILED
            else -> (error as? DownloadFailure)?.reason
        }
        telemetry.error(RuntimeError.forJob(reason))
        notify(job) {
            if (generateSequence<Throwable>(error) { it.cause }.any { it is com.nkudrin713.kradnik.telegram.UnconfirmedDelivery }) {
                notifications.unconfirmed(job)
            } else if (error is PlaylistEmptyException) {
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
                if (withContext(Dispatchers.IO) { jobs.statusOf(job.id) } == DownloadJobStatus.PROCESSING) transition()
                return
            } catch (error: Exception) {
                if (!error.isConnectionFailure()) throw error
            }
        }
    }

    private fun Exception.isDatabaseFailure(): Boolean = generateSequence<Throwable>(this) { it.cause }.any {
        it is DataAccessException || it is TransactionException || it is SQLException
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
