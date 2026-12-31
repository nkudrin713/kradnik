package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.queue.ActiveDownloadRegistry
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.concurrent.ScheduledExecutorService

/** N long-lived loops: each claims only when free, so waiting jobs remain in PostgreSQL. */
@Component
@ConditionalOnProperty(name = ["download.worker.enabled"], havingValue = "true", matchIfMissing = true)
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'\${kradnik.role:ALL}' != 'BOT'")
@org.springframework.context.annotation.DependsOn("clusterRuntime")
class DownloadQueueWorker(
    private val jobs: JobStore,
    private val executor: JobExecutor,
    private val activeDownloads: ActiveDownloadRegistry,
    private val workDirCleaner: WorkDirCleaner,
    @Value($$"${download.workers:3}") internal val workers: Int,
    @Value($$"${download.playlist-workers:1}") internal val playlistWorkers: Int,
    @Value($$"${download.worker-delay-ms:15000}") internal val pollDelayMs: Long = 15000,
    runtime: BotTelemetry = BotTelemetry.NONE,
    @Value("\${download.drain-ms:0}") private val drainMs: Long = 0,
) {
    init {
        require(workers >= 0) { "download.workers must be non-negative" }
        require(playlistWorkers >= 0 && workers + playlistWorkers > 0) { "download.playlist-workers must be non-negative" }
        require(pollDelayMs > 0) { "download.worker-delay-ms must be positive" }
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val singles = DownloadWorkerPool("download", workers, pollDelayMs, activeDownloads, runtime)
    private val playlists = DownloadWorkerPool("playlist", playlistWorkers, pollDelayMs, activeDownloads, runtime)

    @PostConstruct
    fun start() {
        workDirCleaner.cleanInterruptedJobs()
        val recovered = jobs.recoverExpired()
        logger.info("Starting {} download and {} playlist workers; recovered {} interrupted jobs", workers, playlistWorkers, recovered)
        try {
            singles.start(jobs, DownloadWorkloadType.SINGLE, executor::process)
            playlists.start(jobs, DownloadWorkloadType.PLAYLIST_AUDIO, executor::process)
        } catch (error: Exception) {
            shutdown()
            throw error
        }
    }

    internal fun signal(workload: String, scheduler: ScheduledExecutorService? = null) {
        when (workload) {
            DownloadWorkloadType.SINGLE.dbValue -> singles.signal(scheduler)
            DownloadWorkloadType.PLAYLIST_AUDIO.dbValue -> playlists.signal(scheduler)
        }
    }

    @PreDestroy
    fun shutdown() {
        singles.drain()
        playlists.drain()
        if (drainMs > 0) {
            val deadline = System.nanoTime() + drainMs * 1_000_000
            while (activeDownloads.snapshot().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(100)
        }
        singles.interrupt()
        playlists.interrupt()
        singles.awaitTermination()
        playlists.awaitTermination()
    }
}
