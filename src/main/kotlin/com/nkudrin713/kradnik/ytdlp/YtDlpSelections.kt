package com.nkudrin713.kradnik.ytdlp

import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.source.MediaSelection

/** Serializes output choices into the existing menu/job format without changing old snapshots. */
internal object YtDlpSelections {
    fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan = when (selection) {
        MediaSelection.OriginalVideo -> spec.copy(source = spec.source.copy(presetName = "${spec.source.platform.dbValue}_video_original"))

        is MediaSelection.Video -> spec.copy(
            source = spec.source.copy(
                formatSelector = selection.audioId?.let { "${selection.videoId}+$it" } ?: selection.videoId,
                presetName = "${spec.source.platform.dbValue}_video_${selection.key.removePrefix("video_")}",
            ),
        )

        is MediaSelection.Audio -> spec.copy(
            source = spec.source.copy(extraArgs = YtDlpPresets.withAudioQuality(spec.source.extraArgs, selection.quality)),
        )

        MediaSelection.Cover -> spec.copy(
            source = spec.source.copy(formatSelector = "best", extraArgs = emptyList(), presetName = "${spec.source.platform.dbValue}_cover"),
            outputType = OutputType.COVER,
        )

        is MediaSelection.Post -> spec.copy(
            source = spec.source.copy(presetName = "${spec.source.platform.dbValue}_post"),
            outputType = OutputType.POST,
            postText = selection.text,
        )

        MediaSelection.VideoCollection -> spec.copy(
            source = spec.source.copy(presetName = "${spec.source.platform.dbValue}_videos"),
            outputType = OutputType.POST,
        )
    }
}
