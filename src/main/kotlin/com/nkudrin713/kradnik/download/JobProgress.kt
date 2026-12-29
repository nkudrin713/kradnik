package com.nkudrin713.kradnik.download

data class PlaylistProgress(val total: Int, val successful: Int, val failed: Int, val active: List<PlaylistAudioEntry>, val longWait: Boolean = false)

fun interface JobProgress {
    fun update(phase: DownloadPhase)
    fun playlist(progress: PlaylistProgress) {}
}

enum class DownloadPhase { DOWNLOADING, PACKING, UPLOADING }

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
