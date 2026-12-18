package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.SourceRequest

/** Shared by menus, queued jobs and execution. Progress belongs to the job. */
sealed interface DownloadPlan {
    val source: SourceRequest
    val platform: DownloadPlatform get() = source.ref.platform
    val cacheKey: String
    val outputType: OutputType
    val workloadType: DownloadWorkloadType
}

data class SinglePlan(
    override val source: SourceRequest,
    override val outputType: OutputType,
    override val cacheKey: String,
    val postText: String? = null,
    val subtitles: Boolean = false,
) : DownloadPlan {
    override val workloadType get() = DownloadWorkloadType.SINGLE

    fun withAudioQuality(quality: String): SinglePlan = copy(source = source.copy(audioQuality = quality))
}

data class PlaylistPlan(
    override val source: SourceRequest,
    override val cacheKey: String,
    val entries: List<PlaylistAudioEntry>,
    val title: String? = null,
    val deliveryMode: PlaylistDeliveryMode = PlaylistDeliveryMode.AUDIO_MESSAGES,
) : DownloadPlan {
    override val workloadType get() = DownloadWorkloadType.PLAYLIST_AUDIO
    override val outputType get() = OutputType.AUDIO
}
