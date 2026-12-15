package com.nkudrin713.kradnik.download.source

import com.nkudrin713.kradnik.download.platform.DownloadPlatform

data class SourceRef(
    val platform: DownloadPlatform,
    val originalUrl: String,
    val normalizedUrl: String,
)

data class ExtractorSettings(
    val formatSelector: String,
    val extraArgs: List<String> = emptyList(),
)

/** Audio quality can be adjusted at execution time without rewriting the saved settings. */
data class SourceRequest(
    val ref: SourceRef,
    val presetName: String,
    val extractor: ExtractorSettings? = null,
    val audioQuality: String? = null,
) {
    fun requireExtractor(): ExtractorSettings = requireNotNull(extractor) { "Missing extractor settings for $presetName" }
}
