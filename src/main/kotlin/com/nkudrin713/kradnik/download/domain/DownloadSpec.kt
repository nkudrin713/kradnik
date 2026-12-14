package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform

/** Saved selection shared by the menu and the queued job. Progress is stored separately. */
data class DownloadSpec(
    val originalUrl: String,
    val normalizedUrl: String,
    val cacheKey: String,
    val outputType: OutputType,
    val platform: DownloadPlatform,
    val formatSelector: String,
    val extraArgs: List<String> = emptyList(),
    val presetName: String,
    val postText: String? = null,
    val workloadType: DownloadWorkloadType = DownloadWorkloadType.SINGLE,
    val playlistDeliveryMode: PlaylistDeliveryMode = PlaylistDeliveryMode.AUDIO_MESSAGES,
    val playlistTitle: String? = null,
    val playlistEntries: List<PlaylistAudioEntry> = emptyList(),
)
