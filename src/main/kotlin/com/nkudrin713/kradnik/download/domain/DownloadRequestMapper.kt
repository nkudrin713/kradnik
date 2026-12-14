package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.source.SourceRequest

/** Reads persisted selections verbatim; never rebuilds presets or versions an existing job key. */
object DownloadRequestMapper {
    fun single(job: DownloadJob): SingleMediaRequest = single(job.spec)

    fun single(spec: DownloadSpec): SingleMediaRequest {
        require(spec.workloadType == DownloadWorkloadType.SINGLE)
        return SingleMediaRequest(source(spec), spec.outputType, spec.cacheKey, spec.postText)
    }

    fun source(spec: DownloadSpec): SourceRequest = SourceRequest.fromSpec(spec)

    fun playlist(job: DownloadJob): PlaylistAudioRequest {
        val spec = job.spec
        require(spec.workloadType == DownloadWorkloadType.PLAYLIST_AUDIO)
        return PlaylistAudioRequest(spec.playlistEntries.toList(), spec.playlistTitle, spec.playlistDeliveryMode, job.playlistResults.toList(), source(spec).takeIf { it.formatSelector.isNotBlank() })
    }
}
