package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform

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
