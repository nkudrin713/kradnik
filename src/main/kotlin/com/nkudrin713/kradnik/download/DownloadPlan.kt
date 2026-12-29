package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.SourceRequest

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

enum class OutputType(val dbValue: String) {
    VIDEO("video"),
    AUDIO("audio"),
    COVER("cover"),
    IMAGES("images"),
    POST("post"),
    ;

    companion object {
        fun fromDb(value: String): OutputType = entries.firstOrNull { it.dbValue == value }
            ?: throw IllegalArgumentException("Unknown output type: $value")
    }
}

enum class DownloadWorkloadType(val dbValue: String) {
    SINGLE("single"),
    PLAYLIST_AUDIO("playlist_audio"),
    ;

    companion object {
        fun fromDb(value: String): DownloadWorkloadType = entries.firstOrNull { it.dbValue == value }
            ?: throw IllegalArgumentException("Unknown download workload type: $value")
    }
}
