package com.nkudrin713.kradnik.download.youtube

import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.identity.ResultKeyFactory
import com.nkudrin713.kradnik.download.identity.extractQueryParameter
import com.nkudrin713.kradnik.download.identity.parseUrlOrNull
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformDownloadSpecs
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.MediaSelection
import com.nkudrin713.kradnik.download.source.PlaylistSourceAdapter
import com.nkudrin713.kradnik.download.source.PreparedSource
import com.nkudrin713.kradnik.download.source.SingleSourceAdapter
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.ytdlp.YtDlpPreparedSource
import com.nkudrin713.kradnik.ytdlp.YtDlpPresets
import com.nkudrin713.kradnik.ytdlp.YtDlpSelections
import com.nkudrin713.kradnik.ytdlp.YtDlpService
import com.nkudrin713.kradnik.ytdlp.toMediaMetadata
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
) : SingleSourceAdapter,
    PlaylistSourceAdapter {
    override val platform = DownloadPlatform.YOUTUBE
    override fun supports(url: String): Boolean = isYouTubeHost(url)
    override fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan {
        val selected = YtDlpSelections.select(spec, selection)
        return when (selection) {
            MediaSelection.OriginalVideo, is MediaSelection.Video ->
                selected.copy(cacheKey = ResultKeyFactory.choice(selected.cacheKey, "audio-language:v1"))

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
    override suspend fun inspect(request: SourceRequest): PreparedSource = YtDlpPreparedSource(ytDlp.extractCatalogMetadata(request, sourceOptions()).toMediaMetadata())

    override suspend fun prepare(plan: SinglePlan): PreparedSource {
        val options = sourceOptions(audio = plan.outputType == OutputType.AUDIO)
        return YtDlpPreparedSource(ytDlp.extractMetadata(plan.source, options).toMediaMetadata())
    }

    override suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile {
        require(prepared is YtDlpPreparedSource)
        return ytDlp.download(plan.source, directory, sourceOptions(audio = plan.outputType == OutputType.AUDIO))
    }

    override suspend fun playlist(url: String, audioQuality: String): PlaylistPlan? {
        if (!supports(url)) return null
        val original = url.trim()
        val uri = parseUrlOrNull(original) ?: return null
        val id = extractQueryParameter(uri, "list")?.takeIf(String::isNotBlank) ?: return null
        val metadata = ytDlp.extractPlaylistMetadata(original, sourceOptions())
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
            source = SourceRequest(
                SourceRef(platform, original, "https://www.youtube.com/playlist?list=$id"),
                presetName = "youtube_playlist_audio_${audioQuality.removeSuffix("K")}",
                extractor = ExtractorSettings(
                    formatSelector = YtDlpPresets.AUDIO_FORMAT,
                    extraArgs = YtDlpPresets.playlistAudioArgs(audioQuality),
                ),
            ),
            cacheKey = "youtube:playlist:$id:audio:${audioQuality.removeSuffix("K")}:cbr:v1",
            title = metadata.title,
            entries = entries,
        )
    }

    override fun playlistItemUrl(entry: PlaylistAudioEntry): String = "https://www.youtube.com/watch?v=" + URLEncoder.encode(entry.sourceId, StandardCharsets.UTF_8)

    override fun playlistItemCacheKey(entry: PlaylistAudioEntry, source: SourceRequest): String {
        val args = playlistSettings(source).extraArgs
        val quality = args.getOrNull(args.indexOf("--audio-quality") + 1)?.takeIf { "--audio-quality" in args } ?: "96K"
        return if (quality == "96K") {
            ResultKeyFactory.choice(ResultKeyFactory.source("youtube:video:${entry.sourceId}", OutputType.AUDIO, "youtube_audio"), ResultKeyFactory.audioSuffix("96K"))
        } else {
            "youtube:video:${entry.sourceId}:playlist_audio:$quality:cbr:v1"
        }
    }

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

    private fun sourceOptions(audio: Boolean = false): List<String> = buildList {
        val provider = poTokenProviderUrl.trim().trimEnd('/')
        if (audio || provider.isNotEmpty()) {
            addAll(listOf("--extractor-args", "youtube:player_client=default"))
        }
        if (provider.isNotEmpty()) {
            addAll(listOf("--extractor-args", "youtubepot-bgutilhttp:base_url=$provider"))
        }
    }
}
