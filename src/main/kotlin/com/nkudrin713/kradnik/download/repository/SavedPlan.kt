package com.nkudrin713.kradnik.download.repository

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.util.StdConverter
import com.nkudrin713.kradnik.download.domain.DownloadPlan
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest

/** Flat menu format shared with older deployments. */
internal data class SavedPlan(
    val originalUrl: String,
    val normalizedUrl: String,
    val cacheKey: String,
    val outputType: OutputType,
    val platform: DownloadPlatform,
    val formatSelector: String,
    val extraArgs: List<String> = emptyList(),
    val presetName: String,
    val postText: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
    val subtitles: Boolean = false,
    val workloadType: DownloadWorkloadType = DownloadWorkloadType.SINGLE,
    val playlistDeliveryMode: PlaylistDeliveryMode = PlaylistDeliveryMode.AUDIO_MESSAGES,
    val playlistTitle: String? = null,
    val playlistEntries: List<PlaylistAudioEntry> = emptyList(),
) {
    fun toPlan(): DownloadPlan {
        val source = SourceRequest(
            SourceRef(platform, originalUrl, normalizedUrl),
            presetName,
            if (formatSelector.isEmpty() && extraArgs.isEmpty()) null else ExtractorSettings(formatSelector, extraArgs),
        )
        return when (workloadType) {
            DownloadWorkloadType.SINGLE -> SinglePlan(source, outputType, cacheKey, postText, subtitles)
            DownloadWorkloadType.PLAYLIST_AUDIO -> PlaylistPlan(source, cacheKey, playlistEntries, playlistTitle, playlistDeliveryMode)
        }
    }

    class Read : StdConverter<SavedPlan, DownloadPlan>() {
        override fun convert(value: SavedPlan): DownloadPlan = value.toPlan()
    }

    class Write : StdConverter<DownloadPlan, SavedPlan>() {
        override fun convert(value: DownloadPlan): SavedPlan = from(value)
    }

    companion object {
        fun from(value: DownloadPlan): SavedPlan {
            val playlist = value as? PlaylistPlan
            return SavedPlan(
                originalUrl = value.source.ref.originalUrl,
                normalizedUrl = value.source.ref.normalizedUrl,
                cacheKey = value.cacheKey,
                outputType = value.outputType,
                platform = value.source.ref.platform,
                formatSelector = value.source.extractor?.formatSelector.orEmpty(),
                extraArgs = value.source.extractor?.extraArgs.orEmpty(),
                presetName = value.source.presetName,
                postText = (value as? SinglePlan)?.postText,
                subtitles = (value as? SinglePlan)?.subtitles == true,
                workloadType = value.workloadType,
                playlistDeliveryMode = playlist?.deliveryMode ?: PlaylistDeliveryMode.AUDIO_MESSAGES,
                playlistTitle = playlist?.title,
                playlistEntries = playlist?.entries.orEmpty(),
            )
        }
    }
}
