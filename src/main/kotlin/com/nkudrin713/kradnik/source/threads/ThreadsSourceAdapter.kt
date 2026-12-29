package com.nkudrin713.kradnik.source.threads

import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PostMediaKind
import com.nkudrin713.kradnik.download.ResultKeyFactory
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.UnsupportedUrlException
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.MediaContentType
import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.source.PlatformDownloadSpecs
import com.nkudrin713.kradnik.source.PostOptions
import com.nkudrin713.kradnik.source.PostSourceAdapter
import com.nkudrin713.kradnik.source.PreparedPostSource
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourcePost
import com.nkudrin713.kradnik.source.SourcePostItem
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.source.ytdlp.YtDlpMetadataDto
import com.nkudrin713.kradnik.source.ytdlp.YtDlpPresets
import com.nkudrin713.kradnik.source.ytdlp.YtDlpSelections
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import com.nkudrin713.kradnik.source.ytdlp.toMediaMetadata
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class ThreadsSourceAdapter(
    private val ytDlp: YtDlpService,
    @Value($$"${download.yt-dlp.plugin-directory:yt-dlp-plugins}") private val pluginDirectory: String = "yt-dlp-plugins",
) : PostSourceAdapter {
    override val platform = DownloadPlatform.THREADS
    override fun supports(url: String): Boolean = isThreadsHost(url)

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
