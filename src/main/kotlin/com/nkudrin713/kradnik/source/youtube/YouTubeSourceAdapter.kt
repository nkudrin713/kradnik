package com.nkudrin713.kradnik.source.youtube

import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.ResultKeyFactory
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.MediaSelection
import com.nkudrin713.kradnik.source.PlatformDownloadSpecs
import com.nkudrin713.kradnik.source.PlaylistAudioMatch
import com.nkudrin713.kradnik.source.PlaylistSourceAdapter
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.source.SourceThrottle
import com.nkudrin713.kradnik.source.extractQueryParameter
import com.nkudrin713.kradnik.source.limited
import com.nkudrin713.kradnik.source.parseUrlOrNull
import com.nkudrin713.kradnik.source.ytdlp.YtDlpException
import com.nkudrin713.kradnik.source.ytdlp.YtDlpPreparedSource
import com.nkudrin713.kradnik.source.ytdlp.YtDlpPresets
import com.nkudrin713.kradnik.source.ytdlp.YtDlpSelections
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import com.nkudrin713.kradnik.source.ytdlp.toMediaMetadata
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path

@Component
class YouTubeSourceAdapter(
    private val ytDlp: YtDlpService,
    @Value($$"${download.youtube.po-token-provider-url:}") private val poTokenProviderUrl: String = "",
    private val throttle: SourceThrottle? = null,
    @param:Value("\${download.youtube.fast-catalog:true}") private val fastCatalog: Boolean = true,
) : PlaylistSourceAdapter {
    override val platform = DownloadPlatform.YOUTUBE
    override fun supports(url: String): Boolean = isYouTubeHost(url)
    override fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan {
        val selected = YtDlpSelections.select(spec, selection)
        return when (selection) {
            MediaSelection.OriginalVideo, is MediaSelection.Video ->
                selected.copy(cacheKey = ResultKeyFactory.audioLanguage(selected.cacheKey))

            else -> selected
        }
    }
    override fun resolve(url: String): PlatformDownloadSpecs {
        val media = parseYouTubeMediaUrl(url)
        val ref = SourceRef(platform, media.original, media.normalized)

        return PlatformDownloadSpecs(
            primary = ResultKeyFactory.single(
                ref,
                "youtube:video:${media.id}",
                OutputType.VIDEO,
                presetName = "youtube_h264_mobile_2gb",
                extractor = ExtractorSettings(
                    formatSelector = "bv[height<=1280][vcodec^=avc1][ext=mp4]+ba[acodec^=mp4a][ext=m4a]/" +
                        "b[height<=1280][vcodec^=avc1][ext=mp4]/" +
                        "b[height<=1280]/best",
                    extraArgs = YtDlpPresets.MERGE_MP4_ARGS,
                ),
            ),
            audio = ResultKeyFactory.single(
                ref,
                "youtube:video:${media.id}",
                OutputType.AUDIO,
                "youtube_audio",
                ExtractorSettings(YtDlpPresets.AUDIO_FORMAT, YtDlpPresets.TAGGED_MP3_ARGS),
            ),
        )
    }
    override suspend fun inspect(request: SourceRequest): PreparedSource {
        if (fastCatalog && request.extractor != null) {
            try {
                val metadata = ytDlp.extractCatalogMetadata(request, sourceOptions(fast = true))
                val formats = metadata.formats.orEmpty()
                val video = formats.any { !it.formatId.isNullOrBlank() && it.height != null && !it.vcodec.isNullOrBlank() && it.vcodec != "none" }
                val audio = formats.any { !it.formatId.isNullOrBlank() && !it.acodec.isNullOrBlank() && it.acodec != "none" }
                if (video && audio) {
                    return YtDlpPreparedSource(metadata.toMediaMetadata())
                }
            } catch (error: YtDlpException) {
                if (error.rateLimited || error.reason != DownloadFailureReason.FORMAT_UNAVAILABLE) throw error
            }
        }
        return YtDlpPreparedSource(ytDlp.extractCatalogMetadata(request, sourceOptions()).toMediaMetadata())
    }

    override suspend fun prepare(plan: SinglePlan): PreparedSource {
        val options = sourceOptions(audio = plan.outputType == OutputType.AUDIO)
        return YtDlpPreparedSource(ytDlp.extractMetadata(plan.source, options, includeSubtitles = plan.subtitles).toMediaMetadata())
    }

    override suspend fun captions(plan: SinglePlan, language: String, directory: Path): Path? = ytDlp.downloadCaptions(plan.source, directory, language, sourceOptions())

    override suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile {
        require(prepared is YtDlpPreparedSource)
        return ytDlp.download(plan.source, directory, sourceOptions(audio = plan.outputType == OutputType.AUDIO))
    }

    override suspend fun playlist(url: String, audioQuality: String): PlaylistPlan? {
        if (!supports(url)) return null
        val original = url.trim()
        val uri = parseUrlOrNull(original) ?: return null
        val id = extractQueryParameter(uri, "list")?.takeIf(String::isNotBlank) ?: return null
        val metadata = throttle.limited(platform) { ytDlp.extractPlaylistMetadata(original, sourceOptions()) }
        val entries = metadata.entries.orEmpty().mapIndexedNotNull { index, item ->
            val sourceId = item.id?.takeIf(String::isNotBlank) ?: return@mapIndexedNotNull null
            PlaylistAudioEntry(
                position = index + 1,
                sourceId = sourceId,
                url = item.webpageUrl?.takeIf(String::isNotBlank)
                    ?: item.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?: "https://www.youtube.com/watch?v=$sourceId",
                title = item.title?.takeIf(String::isNotBlank) ?: "Audio ${index + 1}",
                durationSeconds = item.duration?.takeIf { it >= BigDecimal.ZERO }?.setScale(0, RoundingMode.DOWN)?.toInt(),
            )
        }
        return PlaylistPlan(
            source = playlistSource(SourceRef(platform, original, "https://www.youtube.com/playlist?list=$id"), audioQuality),
            cacheKey = "youtube:playlist:$id:audio:${audioQuality.removeSuffix("K")}:cbr:v1",
            title = metadata.title,
            entries = entries,
        )
    }

    override fun playlistItemUrl(entry: PlaylistAudioEntry): String = "https://www.youtube.com/watch?v=" + URLEncoder.encode(entry.sourceId, StandardCharsets.UTF_8)

    private fun playlistSource(ref: SourceRef, quality: String) = SourceRequest(
        ref,
        "youtube_playlist_audio_${quality.removeSuffix("K")}",
        ExtractorSettings(YtDlpPresets.AUDIO_FORMAT, YtDlpPresets.playlistAudioArgs(quality)),
    )

    override fun playlistAudioMatch(plan: SinglePlan): PlaylistAudioMatch? {
        val settings = plan.source.extractor ?: return null
        val quality = settings.audioQuality() ?: return null
        if (settings.formatSelector != YtDlpPresets.AUDIO_FORMAT || settings.extraArgs != YtDlpPresets.withAudioQuality(YtDlpPresets.TAGGED_MP3_ARGS, quality)) return null
        val uri = parseUrlOrNull(plan.source.ref.normalizedUrl) ?: return null
        val id = extractQueryParameter(uri, "v") ?: return null
        if (plan.cacheKey != trackKey(id, quality)) return null
        return PlaylistAudioMatch(id, playlistSource(plan.source.ref, quality))
    }

    override fun playlistItemCacheKey(entry: PlaylistAudioEntry, source: SourceRequest): String? {
        val settings = playlistSettings(source)
        if (settings.formatSelector !in listOf(YtDlpPresets.AUDIO_FORMAT, "ba", "bestaudio")) return null
        val quality = settings.audioQuality() ?: return null
        if (settings.extraArgs != YtDlpPresets.playlistAudioArgs(quality)) return null
        return trackKey(entry.sourceId, quality)
    }

    private fun ExtractorSettings.audioQuality(): String? {
        val index = extraArgs.indexOf(YtDlpPresets.AUDIO_QUALITY_ARG)
        return if (index < 0) null else extraArgs.getOrNull(index + 1)
    }

    private fun trackKey(id: String, quality: String) = ResultKeyFactory.audio(
        ResultKeyFactory.source("youtube:video:$id", OutputType.AUDIO, "youtube_audio"),
        quality,
    )

    override suspend fun downloadPlaylistItem(entry: PlaylistAudioEntry, directory: Path, source: SourceRequest): DownloadedFile {
        val ref = SourceRef(platform, entry.url, "https://www.youtube.com/watch?v=${entry.sourceId}")
        val saved = playlistSettings(source)
        val settings = when (saved.formatSelector) {
            YtDlpPresets.AUDIO_FORMAT, "ba", "bestaudio" -> saved.copy(formatSelector = YtDlpPresets.AUDIO_FORMAT_WITH_VIDEO_FALLBACK)
            else -> saved
        }
        return ytDlp.download(source.copy(ref = ref, extractor = settings), directory, sourceOptions(audio = true))
    }

    private fun playlistSettings(source: SourceRequest): ExtractorSettings = source.extractor?.takeIf { it.formatSelector.isNotBlank() }
        ?: ExtractorSettings(YtDlpPresets.AUDIO_FORMAT, YtDlpPresets.playlistAudioArgs("96K"))

    private fun sourceOptions(audio: Boolean = false, fast: Boolean = false): List<String> = buildList {
        val provider = poTokenProviderUrl.trim().trimEnd('/')
        if (fast) {
            addAll(listOf("--extractor-args", "youtube:player_client=visionos"))
        } else if (audio || provider.isNotEmpty()) {
            addAll(listOf("--extractor-args", "youtube:player_client=default"))
        }
        if (provider.isNotEmpty()) {
            addAll(listOf("--extractor-args", "youtubepot-bgutilhttp:base_url=$provider"))
        }
    }
}
