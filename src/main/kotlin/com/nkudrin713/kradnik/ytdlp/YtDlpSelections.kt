package com.nkudrin713.kradnik.ytdlp

import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.source.DownloadSettings
import com.nkudrin713.kradnik.download.source.MediaSelection
import com.nkudrin713.kradnik.download.source.SourceRequest

/** Serializes output choices into the existing menu/job format without changing old snapshots. */
internal object YtDlpSelections {
    fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan {
        val source = spec.source
        val settings = source.settings
        val platform = source.ref.platform.dbValue

        fun selected(config: DownloadSettings, output: OutputType = spec.outputType, text: String? = spec.postText): SinglePlan = spec.copy(
            source = source.copy(settings = config),
            outputType = output,
            postText = text,
        )

        return when (selection) {
            MediaSelection.OriginalVideo -> selected(settings.copy(presetName = "${platform}_video_original"))

            is MediaSelection.Video -> selected(
                settings.copy(
                    formatSelector = selection.audioId?.let { "${selection.videoId}+$it" } ?: selection.videoId,
                    presetName = "${platform}_video_${selection.key.removePrefix("video_")}",
                ),
            )

            is MediaSelection.Audio -> selected(settings.copy(extraArgs = YtDlpPresets.withAudioQuality(settings.extraArgs, selection.quality)))

            MediaSelection.Cover -> selected(DownloadSettings("${platform}_cover", "best"), OutputType.COVER)

            is MediaSelection.Post -> selected(settings.copy(presetName = "${platform}_post"), OutputType.POST, selection.text)

            MediaSelection.VideoCollection -> selected(settings.copy(presetName = "${platform}_videos"), OutputType.POST)
        }
    }

    fun postItem(request: SourceRequest, index: Int): SourceRequest {
        val args = request.settings.extraArgs + listOf("--playlist-items", (index + 1).toString())
        return request.copy(settings = request.settings.copy(extraArgs = args))
    }
}
