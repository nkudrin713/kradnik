package com.nkudrin713.kradnik.source.instagram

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
import com.nkudrin713.kradnik.source.PlatformDownloadSpecs
import com.nkudrin713.kradnik.source.PostOptions
import com.nkudrin713.kradnik.source.PostSourceAdapter
import com.nkudrin713.kradnik.source.PreparedPostSource
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourcePost
import com.nkudrin713.kradnik.source.SourcePostItem
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.source.ytdlp.YtDlpException
import com.nkudrin713.kradnik.source.ytdlp.YtDlpPresets
import com.nkudrin713.kradnik.source.ytdlp.YtDlpSelections
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import com.nkudrin713.kradnik.source.ytdlp.toMediaMetadata
import org.springframework.stereotype.Component
import java.nio.file.Path

@Component
class InstagramSourceAdapter(private val instagram: InstagramEmbedDownloader, private val ytDlp: YtDlpService) : PostSourceAdapter {
    override val platform = DownloadPlatform.INSTAGRAM
    override fun supports(url: String): Boolean = isInstagramHost(url)

    override fun resolve(url: String): PlatformDownloadSpecs {
        val media = parseInstagramMediaUrl(url)
        val normalized = media?.normalized
            ?: parseInstagramShareUrl(url)?.toString()
            ?: throw UnsupportedUrlException("Instagram URL is not supported")
        val ref = SourceRef(platform, url.trim(), normalized)
        val identity = media?.key ?: "share:${normalized.substringAfter("/share/")}"
        val cacheKeyPrefix = "instagram:$identity"
        return PlatformDownloadSpecs(
            primary = ResultKeyFactory.single(
                ref,
                cacheKeyPrefix,
                OutputType.VIDEO,
                presetName = "instagram_mobile_video",
                extractor = ExtractorSettings(
                    formatSelector = "bv*[height<=1280][vcodec^=avc1][ext=mp4]+ba[acodec^=mp4a][ext=m4a]/" +
                        "b[height<=1280][vcodec^=avc1][ext=mp4]/" +
                        "b[height<=1280]/best",
                    extraArgs = YtDlpPresets.MERGE_MP4_ARGS,
                ),
            ),
            audio = ResultKeyFactory.single(
                ref,
                cacheKeyPrefix,
                OutputType.AUDIO,
                "instagram_audio",
                ExtractorSettings(YtDlpPresets.AUDIO_FORMAT_WITH_VIDEO_FALLBACK, YtDlpPresets.MP3_AUDIO_ARGS),
            ),
        )
    }

    override suspend fun inspect(request: SourceRequest): InstagramPreparedSource {
        val share = parseInstagramShareUrl(request.ref.originalUrl)
        val canonical = share?.let { instagram.resolveShare(it) }
        val source = if (canonical == null) request else request.copy(ref = SourceRef(platform, canonical, canonical))
        val prepared = try {
            instagram.prepare(source)
        } catch (embedError: InstagramEmbedException) {
            if (embedError.rateLimited) throw embedError
            val metadata = try {
                ytDlp.extractImageMetadata(source)
            } catch (fallbackError: YtDlpException) {
                if (fallbackError.reason != DownloadFailureReason.SOURCE_FAILED) {
                    fallbackError.addSuppressed(embedError)
                    throw fallbackError
                }
                embedError.addSuppressed(fallbackError)
                throw embedError
            }
            instagram.prepareFromMetadata(source, metadata) ?: throw embedError
        }
        return InstagramPreparedSource(prepared, canonical)
    }

    override suspend fun downloadPostItem(request: SourceRequest, prepared: PreparedPostSource, index: Int, directory: Path): DownloadedFile {
        require(prepared is InstagramPreparedSource)
        val item = prepared.content.items[index]
        return if (item.uri != null) {
            instagram.downloadItem(item, directory)
        } else {
            ytDlp.download(YtDlpSelections.postItem(request, index), directory)
        }
    }

    override suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile {
        require(prepared is InstagramPreparedSource)
        return when {
            plan.outputType == OutputType.IMAGES -> instagram.downloadImages(prepared.content, directory)
            plan.outputType == OutputType.VIDEO && prepared.content.mediaUri != null -> instagram.download(prepared.content, directory)
            else -> ytDlp.download(plan.source, directory)
        }
    }
}

data class InstagramPreparedSource(
    val content: InstagramPreparedDownload,
    override val canonicalUrl: String? = null,
) : PreparedPostSource {
    override val options get() = if (metadata.contentType == MediaContentType.VIDEO) PostOptions.POST_AND_MEDIA else PostOptions.POST_ONLY
    override val post = SourcePost(
        content.items.mapIndexed { index, item -> SourcePostItem(item.kind, index.toString()) },
        content.metadata.description,
        authorUsername = content.metadata.channel ?: content.metadata.uploader,
    )
    override val metadata = content.metadata.toMediaMetadata().copy(
        contentType = when {
            content.items.all { it.kind == PostMediaKind.PHOTO } -> MediaContentType.IMAGES
            content.items.size > 1 -> MediaContentType.CAROUSEL
            else -> MediaContentType.VIDEO
        },
    )
}
