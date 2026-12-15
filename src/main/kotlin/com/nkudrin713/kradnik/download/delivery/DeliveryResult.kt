package com.nkudrin713.kradnik.download.delivery

import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult

/** A completed delivery can be recorded again without sending the media again. */
sealed interface DeliveryResult {
    val receipt: String

    data class Single(override val receipt: String, val adjustedKey: String? = null) : DeliveryResult
    data class Playlist(override val receipt: String, val successfulCount: Int, val failures: List<PlaylistAudioResult>) : DeliveryResult
}
