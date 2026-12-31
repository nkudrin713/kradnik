package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.observability.RuntimeError
import com.nkudrin713.kradnik.queue.ActiveDownloadRegistry
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobStore
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/** Executes claimed jobs without prefetch; queue owners perform recovery before starting the pool. */
internal class DownloadWorkerPool(
    private val category: String,
    private val workers: Int,
    private val pollDelayMs: Long,
    private val activeDownloads: ActiveDownloadRegistry,
    private val runtime: BotTelemetry,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val executor = Executors.newFixedThreadPool(workers.coerceAtLeast(1)) { task -> Thread(task, "$category-worker") }

    // One pending wakeup per pool. Only a free slot can take it and claim a job.
    private val wake = ArrayBlockingQueue<Unit>(1)

    private val signals = AtomicLong()
    private var pending: Any? = null

    @Synchronized
    fun signal(scheduler: ScheduledExecutorService?) {
        if (workers == 0 || executor.isShutdown) return
        signals.incrementAndGet()
        if (scheduler == null) {
            refill()
        } else if (pending == null && wake.isEmpty()) {
            // Only shared notifications compete across replicas. A local refill supersedes the timer.
            val ticket = Any()
            pending = ticket
            scheduler.schedule({
                synchronized(this) {
                    if (pending === ticket) refill()
                }
            }, Random.nextLong(16), TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    private fun refill() {
        pending = null
        wake.offer(Unit)
    }

    fun start(jobs: JobStore, workload: DownloadWorkloadType, process: suspend (DownloadJob) -> Unit) {
        if (workers == 0) return
        refill()
        repeat(workers) { index ->
            val id = "$category-${index + 1}"
            runtime.register(id, category)
            executor.execute { work(id, jobs, workload, process) }
        }
    }

    private fun work(id: String, jobs: JobStore, workload: DownloadWorkloadType, process: suspend (DownloadJob) -> Unit) {
        try {
            while (!executor.isShutdown && !Thread.currentThread().isInterrupted) {
                try {
                    runtime.state(id, "IDLE")
                    wake.take()
                    if (executor.isShutdown) return
                    val generation = signals.get()
                    val (job, hasMore) = jobs.claimNext(workload) ?: continue
                    if (hasMore) refill()
                    logger.info("JOB[{}] claimed attempt={} pool={}", job.id, job.attempt, id)
                    runtime.busy(id, job.id, job.spec.platform.name)
                    try {
                        runBlocking(job.claim) {
                            activeDownloads.run(job.claim) { process(job) }
                        }
                    } finally {
                        // A new signal may already have been consumed while this job blocked its user.
                        if (hasMore || signals.get() != generation) refill()
                        runtime.state(id, "IDLE")
                    }
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                } catch (error: Exception) {
                    runtime.error(RuntimeError.WORKER)
                    runtime.state(id, "BACKOFF")
                    logger.error("{} worker iteration failed", category, error)
                    try {
                        Thread.sleep(pollDelayMs)
                        refill()
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
        } finally {
            runtime.state(id, "STOPPED")
        }
    }

    fun drain() {
        executor.shutdown()
    }

    fun interrupt() {
        executor.shutdownNow()
    }

    fun awaitTermination() {
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                logger.warn("{} workers did not stop within 30 seconds", category)
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
