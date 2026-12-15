package com.nkudrin713.kradnik.ytdlp

import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.source.MediaSelection
import com.nkudrin713.kradnik.download.source.SourceRequest

/** Serializes output choices into the existing menu/job format without changing old snapshots. */
internal object YtDlpSelections {
    fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan {
        val source = spec.source
        val platform = source.ref.platform.dbValue
        return when (selection) {
            MediaSelection.OriginalVideo -> spec.copy(source = source.copy(presetName = "${platform}_video_original"))

            is MediaSelection.Video -> {
                val selector = selection.audioId?.let { "${selection.videoId}+$it" } ?: selection.videoId
                val preset = "${platform}_video_${selection.key.removePrefix("video_")}"
                spec.copy(source = source.copy(presetName = preset, extractor = source.requireExtractor().copy(formatSelector = selector)))
            }

            is MediaSelection.Audio -> {
                val settings = source.requireExtractor()
                val args = YtDlpPresets.withAudioQuality(settings.extraArgs, selection.quality)
                spec.copy(source = source.copy(extractor = settings.copy(extraArgs = args)))
            }

            MediaSelection.Cover -> spec.copy(source = SourceRequest(source.ref, "${platform}_cover"), outputType = OutputType.COVER, postText = null)

            is MediaSelection.Post -> spec.copy(source = source.copy(presetName = "${platform}_post"), outputType = OutputType.POST, postText = selection.text)

            MediaSelection.VideoCollection -> spec.copy(source = source.copy(presetName = "${platform}_videos"), outputType = OutputType.POST, postText = null)
        }
    }

    fun postItem(request: SourceRequest, index: Int): SourceRequest {
        val settings = request.requireExtractor()
        val args = settings.extraArgs + listOf("--playlist-items", (index + 1).toString())
        return request.copy(extractor = settings.copy(extraArgs = args))
    }
}
