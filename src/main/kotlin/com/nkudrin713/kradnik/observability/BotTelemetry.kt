package com.nkudrin713.kradnik.observability

import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.progress.DownloadPhase

/** Stable execution-boundary contract. Implementations must only update bounded memory, never perform I/O. */
interface BotTelemetry {
    fun register(id: String, category: String) {}
    fun busy(id: String, jobId: Long? = null, platform: String? = null) {}
    fun state(id: String, state: String) {}
    fun phase(jobId: Long, phase: DownloadPhase) {}
    fun playlist(jobId: Long, waiting: Int) {}
    fun item(jobId: Long, started: Boolean) {}
    fun metadataStarted(): String? = null
    fun metadataQueue(delta: Int) {}
    fun error(kind: RuntimeError) {}

    companion object {
        val NONE: BotTelemetry = object : BotTelemetry {}
    }
}

enum class RuntimeError {
    METADATA,
    PLAYLIST_ITEM,
    WORKER,
    METADATA_REJECTED,
    JOB_SOURCE,
    JOB_FORMAT,
    JOB_SIZE,
    JOB_PROCESSING,
    JOB_STORAGE,
    JOB_DELIVERY,
    JOB_DATABASE,
    JOB_OTHER,
    ;

    companion object {
        fun forJob(reason: DownloadFailureReason?): RuntimeError = when (reason) {
            DownloadFailureReason.AUTHENTICATION_REQUIRED,
            DownloadFailureReason.SOURCE_UNAVAILABLE,
            DownloadFailureReason.SOURCE_RATE_LIMITED,
            DownloadFailureReason.SOURCE_REQUEST_FAILED,
            DownloadFailureReason.SOURCE_TIMEOUT,
            DownloadFailureReason.METADATA_UNAVAILABLE,
            DownloadFailureReason.SOURCE_FAILED,
            -> JOB_SOURCE

            DownloadFailureReason.FORMAT_UNAVAILABLE -> JOB_FORMAT

            DownloadFailureReason.TOO_LARGE -> JOB_SIZE

            DownloadFailureReason.PROCESSING_FAILED, DownloadFailureReason.ARCHIVE_FAILED -> JOB_PROCESSING

            DownloadFailureReason.STORAGE_UNAVAILABLE, DownloadFailureReason.DISK_FULL -> JOB_STORAGE

            DownloadFailureReason.DELIVERY_FAILED -> JOB_DELIVERY

            DownloadFailureReason.DATABASE_FAILED -> JOB_DATABASE

            null -> JOB_OTHER
        }
    }
}
