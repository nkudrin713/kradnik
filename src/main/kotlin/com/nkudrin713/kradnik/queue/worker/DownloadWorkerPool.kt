package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.observability.RuntimeError
import com.nkudrin713.kradnik.queue.ActiveDownloadRegistry
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobStore
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

    private val wake = java.util.concurrent.Semaphore(0)

    fun signal() {
        if (wake.availablePermits() == 0) wake.release()
    }

    fun start(jobs: JobStore, workload: DownloadWorkloadType, process: suspend (DownloadJob) -> Unit) {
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
                    val job = jobs.claimNext(workload)
                    if (job == null) {
                        wake.tryAcquire(pollDelayMs + kotlin.random.Random.nextLong(pollDelayMs / 10 + 1), TimeUnit.MILLISECONDS)
                    } else {
                        signal()
                        logger.info("JOB[{}] claimed attempt={} pool={}", job.id, job.attempt, id)
                        runtime.busy(id, job.id, job.spec.platform.name)
                        try {
                            runBlocking(job.claim) {
                                activeDownloads.run(job.claim) { process(job) }
                            }
                        } finally {
                            runtime.state(id, "IDLE")
                        }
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
        wake.release(workers)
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
