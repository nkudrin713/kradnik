package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.source.DownloadPlatform

data class PlaylistAudioEntry(
    val position: Int,
    val sourceId: String,
    val url: String,
    val title: String,
    val durationSeconds: Int?,
    // Old saved playlists have no platform field and belong to YouTube.
    val platform: DownloadPlatform = DownloadPlatform.YOUTUBE,
)

/** An absent position has not finished staging yet. */
enum class PlaylistItemState { STAGED, DELIVERED, FAILED }

data class PlaylistAudioResult(
    val position: Int,
    val fileId: String? = null,
    val error: String? = null,
    val failure: PlaylistItemFailure? = null,
    val state: PlaylistItemState = if (fileId == null) PlaylistItemState.FAILED else PlaylistItemState.STAGED,
) {
    init {
        require((state == PlaylistItemState.FAILED) == (fileId == null))
    }
}

/** Delivery does not change the downloaded media or the playlist queue. */
enum class PlaylistDeliveryMode {
    AUDIO_MESSAGES,
    ZIP,
}

enum class PlaylistItemFailure(val retryable: Boolean = true) {
    DELETED(false),
    PRIVATE(false),
    GEO_BLOCKED(false),
    UNAVAILABLE,
    AUTHENTICATION,
    NO_AUDIO,
    TOO_LARGE(false),
    TIMEOUT,
    RATE_LIMITED,
    NETWORK,
    SOURCE,
    UPLOAD,
    UNKNOWN,
    ;

    companion object {
        fun forReason(reason: DownloadFailureReason): PlaylistItemFailure = when (reason) {
            DownloadFailureReason.TOO_LARGE -> TOO_LARGE
            DownloadFailureReason.SOURCE_REQUEST_FAILED, DownloadFailureReason.SOURCE_FAILED -> SOURCE
            DownloadFailureReason.SOURCE_RATE_LIMITED -> RATE_LIMITED
            DownloadFailureReason.FORMAT_UNAVAILABLE -> NO_AUDIO
            DownloadFailureReason.SOURCE_TIMEOUT -> TIMEOUT
            DownloadFailureReason.AUTHENTICATION_REQUIRED -> AUTHENTICATION
            DownloadFailureReason.SOURCE_UNAVAILABLE -> UNAVAILABLE
            else -> UNKNOWN
        }
    }
}

fun List<PlaylistAudioEntry>.retryableEntries(results: List<PlaylistAudioResult>, resume: Boolean = false): List<PlaylistAudioEntry> {
    val byPosition = results.associateBy { it.position }
    return filter { entry ->
        val result = byPosition[entry.position]
        when (result?.state) {
            PlaylistItemState.FAILED -> (result.failure ?: PlaylistItemFailure.UNKNOWN).retryable
            PlaylistItemState.STAGED -> resume
            PlaylistItemState.DELIVERED, null -> false
        }
    }
}
