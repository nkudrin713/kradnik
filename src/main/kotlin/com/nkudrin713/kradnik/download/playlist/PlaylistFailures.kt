package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistItemFailure
import com.nkudrin713.kradnik.download.domain.PlaylistItemState
import com.nkudrin713.kradnik.localization.MessageKey

object PlaylistRetrySelection {
    fun entries(job: DownloadJob): List<PlaylistAudioEntry> {
        val plan = job.playlistPlan()
        val resume = plan.deliveryMode == PlaylistDeliveryMode.AUDIO_MESSAGES && job.status == DownloadJobStatus.FAILED
        return entries(plan.entries, job.playlistResults, resume)
    }

    fun entries(entries: List<PlaylistAudioEntry>, results: List<PlaylistAudioResult>, resume: Boolean = false): List<PlaylistAudioEntry> {
        val byPosition = results.associateBy { it.position }
        return entries.filter { entry ->
            val result = byPosition[entry.position]
            when (result?.state) {
                PlaylistItemState.FAILED -> (result.failure ?: PlaylistItemFailure.UNKNOWN).retryable
                PlaylistItemState.STAGED -> resume
                PlaylistItemState.DELIVERED, null -> false
            }
        }
    }
}

class PlaylistEmptyException(val failures: List<PlaylistAudioResult>) : IllegalStateException("No playlist items could be downloaded")

class PlaylistOperationException(val userMessage: MessageKey, cause: Throwable? = null) : DownloadFailure(DownloadFailureReason.PROCESSING_FAILED, cause?.message ?: userMessage.key, cause)

internal fun DownloadFailure.itemFailure(position: Int) = PlaylistAudioResult(
    position,
    error = (message ?: javaClass.simpleName).take(1000),
    failure = playlistFailure,
)

internal fun DownloadFailure.isPlaylistSourceFailure(): Boolean = reason in setOf(
    DownloadFailureReason.SOURCE_FAILED,
    DownloadFailureReason.AUTHENTICATION_REQUIRED,
    DownloadFailureReason.SOURCE_UNAVAILABLE,
    DownloadFailureReason.SOURCE_RATE_LIMITED,
    DownloadFailureReason.SOURCE_REQUEST_FAILED,
    DownloadFailureReason.SOURCE_TIMEOUT,
    DownloadFailureReason.FORMAT_UNAVAILABLE,
    DownloadFailureReason.METADATA_UNAVAILABLE,
    DownloadFailureReason.TOO_LARGE,
)
