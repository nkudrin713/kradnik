package com.nkudrin713.kradnik.download.progress

import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.PlaylistItemFailure

/** Presentation of execution events; implementations must keep notification failures from failing a job. */
interface JobNotifications {
    fun forJob(job: DownloadJob): JobProgress
    fun completed(job: DownloadJob)
    fun failed(job: DownloadJob, reason: DownloadFailureReason?, retryCount: Int = 0)
    fun playlistSummary(job: DownloadJob, summary: PlaylistSummary)
}

data class PlaylistSummary(
    val successful: Int,
    val total: Int,
    val failures: List<FailedTrack>,
    val retryCount: Int,
    val includeZip: Boolean,
) {
    val playbackHint: Boolean get() = !includeZip && successful > 1
}

data class FailedTrack(val position: Int, val title: String, val url: String, val reason: PlaylistItemFailure)
