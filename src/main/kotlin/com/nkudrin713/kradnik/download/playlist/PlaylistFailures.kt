package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.FailedTrack
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.PlaylistItemFailure
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.PlaylistSummary
import com.nkudrin713.kradnik.source.SourceRegistry

fun SourceRegistry.playlistSummary(plan: PlaylistPlan, successful: Int, failures: List<PlaylistAudioResult>): PlaylistSummary {
    val entries = plan.entries.associateBy { it.position }
    val tracks = failures.sortedBy { it.position }.mapNotNull { failure ->
        val entry = entries[failure.position] ?: return@mapNotNull null
        FailedTrack(entry.position, entry.title, playlistSource(entry.platform).playlistItemUrl(entry), failure.failure ?: PlaylistItemFailure.UNKNOWN)
    }
    return PlaylistSummary(successful, entries.size, tracks, tracks.count { it.reason.retryable }, plan.deliveryMode == PlaylistDeliveryMode.ZIP)
}

class PlaylistEmptyException(val failures: List<PlaylistAudioResult>) : IllegalStateException("No playlist items could be downloaded")

class PlaylistOperationException(reason: DownloadFailureReason, cause: Throwable, val retryCount: Int = 0) : DownloadFailure(reason, cause.message ?: cause.javaClass.simpleName, cause)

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
