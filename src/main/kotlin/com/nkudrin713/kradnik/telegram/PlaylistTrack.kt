package com.nkudrin713.kradnik.telegram

data class PlaylistTrack(val position: Int, val fileId: String, val title: String, val performer: String? = null, val durationSeconds: Int? = null) {
    companion object {
        const val MAX_BATCH_SIZE = 10
    }
}
