package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformDownloadSpecs
import com.nkudrin713.kradnik.download.platform.UnsupportedPlatformException
import com.nkudrin713.kradnik.download.source.MediaSourceAdapter
import com.nkudrin713.kradnik.download.source.PlaylistSourceAdapter
import com.nkudrin713.kradnik.download.source.PostSourceAdapter
import com.nkudrin713.kradnik.download.source.PreparedPostSource
import com.nkudrin713.kradnik.download.source.PreparedSource
import com.nkudrin713.kradnik.download.source.SingleSourceAdapter
import com.nkudrin713.kradnik.download.source.SourceAdapter
import com.nkudrin713.kradnik.download.source.SourceMediaType
import com.nkudrin713.kradnik.download.source.SourceRequest
import org.springframework.stereotype.Component
import java.nio.file.Path

/** Matches new URLs in registration order and executes saved requests by platform. */
@Component
class SourceRegistry(adapters: List<SourceAdapter>) {
    private val adapters = adapters.associateBy { it.platform }

    init {
        require(this.adapters.size == adapters.size) { "Duplicate source adapters" }
    }

    fun forUrl(url: String): SourceAdapter = adapters.values.firstOrNull { it.supports(url) }
        ?: throw UnsupportedPlatformException("Unsupported platform")

    fun resolve(url: String): PlatformDownloadSpecs = forUrl(url).requireMedia().resolve(url)

    fun media(platform: DownloadPlatform): MediaSourceAdapter = adapters.getValue(platform) as? MediaSourceAdapter
        ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide media")

    fun playlistSource(entry: PlaylistAudioEntry, source: SourceRequest? = null): PlaylistSourceAdapter = adapters.getValue(source?.ref?.platform ?: entry.platform) as? PlaylistSourceAdapter
        ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide a playlist")

    suspend fun inspect(request: SourceRequest): PreparedSource = media(request.ref.platform).inspect(request)

    suspend fun prepare(request: SourceRequest): PreparedSource = media(request.ref.platform).prepare(request)

    suspend fun preparePost(request: SourceRequest): PreparedPostSource = prepare(request) as? PreparedPostSource
        ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide a post")

    suspend fun download(request: SourceRequest, type: SourceMediaType, prepared: PreparedSource, directory: Path): DownloadedFile {
        val source = adapters.getValue(request.ref.platform) as? SingleSourceAdapter
            ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide standalone downloads")
        return source.download(request, type, prepared, directory)
    }

    suspend fun downloadPostItem(request: SourceRequest, prepared: PreparedPostSource, index: Int, directory: Path): DownloadedFile {
        val source = adapters.getValue(request.ref.platform) as? PostSourceAdapter
            ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide a post")
        return source.downloadPostItem(request, prepared, index, directory)
    }
}

internal fun SourceAdapter.requireMedia(): MediaSourceAdapter = this as? MediaSourceAdapter
    ?: throw UnsupportedPlatformException("Source does not support media URLs")
