package com.nkudrin713.kradnik.download.source

import com.nkudrin713.kradnik.download.platform.DownloadPlatform

data class SourceRef(
    val platform: DownloadPlatform,
    val originalUrl: String,
    val normalizedUrl: String,
)

data class DownloadSettings(
    val presetName: String,
    val formatSelector: String,
    val extraArgs: List<String> = emptyList(),
)

/** Audio quality can be adjusted at execution time without rewriting the saved settings. */
data class SourceRequest(
    val ref: SourceRef,
    val settings: DownloadSettings,
    val audioQuality: String? = null,
)

enum class SourceMediaType { VIDEO, AUDIO, IMAGES }
