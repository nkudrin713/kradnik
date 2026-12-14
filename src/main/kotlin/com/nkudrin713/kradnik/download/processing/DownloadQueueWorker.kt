package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.service.ActiveDownloadRegistry
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.observability.BotTelemetry
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

/** N long-lived loops: each claims only when free, so waiting jobs remain in PostgreSQL. */
@Component
@ConditionalOnProperty(name = ["download.worker.enabled"], havingValue = "true", matchIfMissing = true)
class DownloadQueueWorker(
    private val jobs: JobStore,
    private val downloadJobProcessor: DownloadJobProcessor,
    private val playlistJobProcessor: PlaylistJobProcessor,
    activeDownloads: ActiveDownloadRegistry,
    private val workDirCleaner: WorkDirCleaner,
    @Value($$"${download.workers:3}") private val workers: Int,
    @Value($$"${download.playlist-workers:1}") private val playlistWorkers: Int,
    @Value($$"${download.worker-delay-ms:1000}") pollDelayMs: Long = 1000,
    runtime: BotTelemetry = BotTelemetry.NONE,
) {
    init {
        require(workers > 0) { "download.workers must be positive" }
        require(playlistWorkers > 0) { "download.playlist-workers must be positive" }
        require(pollDelayMs > 0) { "download.worker-delay-ms must be positive" }
    }

    private val logger = LoggerFactory.getLogger(javaClass)
    private val singles = DownloadWorkerPool("download", workers, pollDelayMs, activeDownloads, runtime)
    private val playlists = DownloadWorkerPool("playlist", playlistWorkers, pollDelayMs, activeDownloads, runtime)

    @PostConstruct
    fun start() {
        workDirCleaner.cleanInterruptedJobs()
        val recovered = jobs.requeueProcessingJobs()
        logger.info("Starting {} download and {} playlist workers; recovered {} interrupted jobs", workers, playlistWorkers, recovered)
        try {
            singles.start(jobs, DownloadWorkloadType.SINGLE, downloadJobProcessor::process)
            playlists.start(jobs, DownloadWorkloadType.PLAYLIST_AUDIO, playlistJobProcessor::process)
        } catch (error: Exception) {
            shutdown()
            throw error
        }
    }

    @PreDestroy
    fun shutdown() {
        singles.interrupt()
        playlists.interrupt()
        singles.awaitTermination()
        playlists.awaitTermination()
    }
}
