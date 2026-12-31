package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.queue.QueuedJob
import com.nkudrin713.kradnik.telegram.handler.TelegramPollingService
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'\${kradnik.role:ALL}' != 'WORKER'")
class TelegramQueueUpdater(
    private val jobs: JobStore,
    private val sender: TelegramSender,
    private val polling: TelegramPollingService,
    private val database: org.springframework.jdbc.core.JdbcTemplate? = null,
    private val progress: TelegramJobProgress? = null,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val positions = mutableMapOf<Long, Long>()
    private var nextOffset = 0

    @Scheduled(fixedDelay = 10000)
    fun publishRecoveredFailures() {
        if (!polling.ownsPolling() || database == null || progress == null) return
        val notices = database.query("SELECT id, delivery_pending FROM download_jobs WHERE recovery_notice ORDER BY id LIMIT 20") { row, _ ->
            row.getLong("id") to row.getBoolean("delivery_pending")
        }
        for ((id, pending) in notices) {
            if (!polling.ownsPolling()) return
            val job = jobs.findById(id) ?: continue
            try {
                if (pending) progress.unconfirmed(job) else progress.failed(job, null)
                database.update("UPDATE download_jobs SET recovery_notice = false WHERE id = ?", id)
            } catch (error: Exception) {
                logger.warn("JOB[{}] recovery notice failed", id, error)
            }
        }
    }

    @Scheduled(fixedDelay = 5000)
    fun refresh() {
        if (!polling.ownsPolling()) return
        val queued = try {
            jobs.queuedJobs()
        } catch (error: Exception) {
            logger.warn("Queue status refresh failed", error)
            return
        }
        positions.keys.retainAll(queued.map(QueuedJob::id).toSet())
        val counters = mutableMapOf<DownloadWorkloadType, Long>()
        val updates = mutableListOf<Pair<QueuedJob, Long>>()
        for (job in queued) {
            val position = (counters[job.workloadType] ?: 0L) + 1
            counters[job.workloadType] = position
            val id = job.id
            if (job.statusAddress != null && positions[id] != position) updates += job to position
        }
        if (updates.isEmpty()) return
        val start = nextOffset % updates.size
        for (index in 0 until minOf(20, updates.size)) {
            if (!polling.ownsPolling()) return
            val offset = (start + index) % updates.size
            val (job, position) = updates[offset]
            val id = job.id
            nextOffset = (offset + 1) % updates.size
            val address = job.statusAddress ?: continue
            try {
                sender.editQueuedJob(address, id, job.language, job.workloadType, position) { jobs.statusOf(id) == DownloadJobStatus.QUEUED }
                positions[id] = position
            } catch (error: Exception) {
                logger.warn("Queued job status refresh failed: jobId={}", id, error)
            }
        }
    }
}
