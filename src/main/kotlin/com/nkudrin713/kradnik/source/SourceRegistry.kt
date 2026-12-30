package com.nkudrin713.kradnik.source

import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.SinglePlan
import org.springframework.stereotype.Component
import java.nio.file.Path

/** Matches new URLs in registration order and executes saved requests by platform. */
@Component
class SourceRegistry(adapters: List<SourceAdapter>, private val throttle: SourceThrottle? = null) {
    private val adapters = adapters.associateBy { it.platform }

    init {
        require(this.adapters.size == adapters.size) { "Duplicate source adapters" }
    }

    fun forUrl(url: String): SourceAdapter = adapters.values.firstOrNull { it.supports(url) }
        ?: throw UnsupportedPlatformException("Unsupported platform")

    fun resolve(url: String): PlatformDownloadSpecs = forUrl(url).resolve(url)

    fun media(platform: DownloadPlatform): SourceAdapter = adapters.getValue(platform)

    fun playlistSource(platform: DownloadPlatform): PlaylistSourceAdapter = adapters.getValue(platform) as? PlaylistSourceAdapter
        ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide a playlist")

    suspend fun inspect(request: SourceRequest): PreparedSource = throttle.limited(request.ref.platform) { media(request.ref.platform).inspect(request) }

    suspend fun prepare(plan: SinglePlan): PreparedSource = throttle.limited(plan.platform) { media(plan.platform).prepare(plan) }

    suspend fun preparePost(plan: SinglePlan): PreparedPostSource = prepare(plan) as? PreparedPostSource
        ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide a post")

    suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile = throttle.limited(plan.platform) { media(plan.platform).download(plan, prepared, directory) }

    suspend fun downloadPostItem(request: SourceRequest, prepared: PreparedPostSource, index: Int, directory: Path): DownloadedFile {
        val source = media(request.ref.platform) as? PostSourceAdapter
            ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Source does not provide a post")
        return throttle.limited(request.ref.platform) { source.downloadPostItem(request, prepared, index, directory) }
    }
}
