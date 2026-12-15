package com.nkudrin713.kradnik.download.threads

import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.MediaContentType
import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PostMediaKind
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.domain.UnsupportedUrlException
import com.nkudrin713.kradnik.download.identity.ResultKeyFactory
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformDownloadSpecs
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.MediaSelection
import com.nkudrin713.kradnik.download.source.PostOptions
import com.nkudrin713.kradnik.download.source.PostSourceAdapter
import com.nkudrin713.kradnik.download.source.PreparedPostSource
import com.nkudrin713.kradnik.download.source.PreparedSource
import com.nkudrin713.kradnik.download.source.SingleSourceAdapter
import com.nkudrin713.kradnik.download.source.SourcePost
import com.nkudrin713.kradnik.download.source.SourcePostItem
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.ytdlp.YtDlpMetadataDto
import com.nkudrin713.kradnik.ytdlp.YtDlpPresets
import com.nkudrin713.kradnik.ytdlp.YtDlpSelections
import com.nkudrin713.kradnik.ytdlp.YtDlpService
import com.nkudrin713.kradnik.ytdlp.toMediaMetadata
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class ThreadsSourceAdapter(
    private val ytDlp: YtDlpService,
    @Value($$"${download.yt-dlp.plugin-directory:yt-dlp-plugins}") private val pluginDirectory: String = "yt-dlp-plugins",
) : SingleSourceAdapter,
    PostSourceAdapter {
    override val platform = DownloadPlatform.THREADS
    override fun supports(url: String): Boolean = isThreadsHost(url)
    override fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan = YtDlpSelections.select(spec, selection)

    override fun resolve(url: String): PlatformDownloadSpecs {
        val media = parseThreadsMediaUrl(url) ?: throw UnsupportedUrlException("Threads URL is not supported")
        val ref = SourceRef(platform, media.original, media.normalized)
        val video = ResultKeyFactory.single(
            ref,
            "threads:${if (media.shared) "share" else "post"}:${media.id}",
            OutputType.VIDEO,
            "threads_video",
            ExtractorSettings("bv[height<=1280][vcodec^=avc1][ext=mp4]+ba[acodec^=mp4a]/b[height<=1280][ext=mp4]/b[height<=1280]/best", YtDlpPresets.MERGE_MP4_ARGS),
        )
        return PlatformDownloadSpecs(video)
    }

    override suspend fun inspect(request: SourceRequest): ThreadsPreparedSource = post(ytDlp.extractPostMetadata(request, sourceOptions(), formatSelector = null))

    override suspend fun prepare(plan: SinglePlan): ThreadsPreparedSource = post(ytDlp.extractPostMetadata(plan.source, sourceOptions()))

    private fun post(metadata: YtDlpMetadataDto): ThreadsPreparedSource {
        val canonical = metadata.webpageUrl?.let(::parseThreadsMediaUrl)?.takeUnless { it.shared }
            ?: throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Threads post identity is missing")
        val entries = metadata.entries.orEmpty().ifEmpty { listOf(metadata) }
        val post = SourcePost(
            entries.mapIndexed { index, item -> SourcePostItem(PostMediaKind.VIDEO, item.id ?: index.toString()) },
        )
        return ThreadsPreparedSource(
            (entries.singleOrNull() ?: metadata).toMediaMetadata().copy(contentType = if (entries.size > 1) MediaContentType.CAROUSEL else MediaContentType.VIDEO),
            canonical.normalized,
            post,
        )
    }

    override suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile {
        require(prepared is ThreadsPreparedSource && plan.outputType == OutputType.VIDEO && prepared.post.items.size == 1)
        return downloadPostItem(plan.source, prepared, 0, directory)
    }

    override suspend fun downloadPostItem(request: SourceRequest, prepared: PreparedPostSource, index: Int, directory: Path): DownloadedFile {
        require(prepared is ThreadsPreparedSource && index in prepared.post.items.indices)
        return ytDlp.download(YtDlpSelections.postItem(request, index), directory, sourceOptions())
    }

    private fun sourceOptions(): List<String> = listOf("--plugin-dirs", Path.of(pluginDirectory).toAbsolutePath().toString(), "--concat-playlist", "never")
}

data class ThreadsPreparedSource(override val metadata: MediaMetadata, override val canonicalUrl: String, override val post: SourcePost) : PreparedPostSource {
    override val options = if (metadata.contentType == MediaContentType.CAROUSEL) PostOptions.VIDEO_COLLECTION else PostOptions.VIDEO_ONLY
}
