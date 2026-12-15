package com.nkudrin713.kradnik.download.choice

import com.nkudrin713.kradnik.download.SourceRegistry
import com.nkudrin713.kradnik.download.domain.MediaFormat
import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.identity.ResultKeyFactory
import com.nkudrin713.kradnik.download.limit.AudioUploadPlan
import com.nkudrin713.kradnik.download.limit.AudioUploadPlanner
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.download.limit.estimatedBytes
import com.nkudrin713.kradnik.download.platform.PlatformDownloadSpecs
import com.nkudrin713.kradnik.download.source.MediaSelection
import com.nkudrin713.kradnik.download.source.PostOptions
import com.nkudrin713.kradnik.download.source.PreparedPostSource
import com.nkudrin713.kradnik.download.source.PreparedSource
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
class MediaChoiceBuilder(private val audioUploadPlanner: AudioUploadPlanner, private val uploadLimits: TelegramUploadLimits, private val messages: Messages, private val sources: SourceRegistry) {
    fun options(specs: PlatformDownloadSpecs, prepared: PreparedSource, language: BotLanguage): List<DownloadChoiceOptionSnapshot> {
        val spec = specs.primary
        val metadata = prepared.metadata
        if (prepared !is PreparedPostSource) return mediaOptions(specs, metadata, language)

        return when (prepared.options) {
            PostOptions.POST_ONLY -> listOf(postOption(spec, prepared.post.text, language))

            PostOptions.POST_AND_MEDIA -> listOf(postOption(spec, prepared.post.text, language)) +
                mediaOptions(specs, metadata, language, allowUnknownOriginalSize = true)

            PostOptions.VIDEO_ONLY -> videoOptions(spec, metadata, language, allowUnknownOriginalSize = true).ifEmpty {
                listOf(option(spec, VIDEO_ORIGINAL_KEY, messages.text(language, MessageKey.CHOICE_ORIGINAL), null, false, language = language))
            }

            PostOptions.VIDEO_COLLECTION -> listOf(
                option(select(spec, MediaSelection.VideoCollection), "videos", messages.text(language, MessageKey.CHOICE_VIDEOS), null, false, language = language),
            )
        }
    }

    private fun postOption(spec: SinglePlan, text: String?, language: BotLanguage): DownloadChoiceOptionSnapshot = option(
        spec = select(spec, MediaSelection.Post(text?.takeIf(String::isNotBlank))),
        key = "post",
        label = messages.text(language, MessageKey.CHOICE_POST),
        sizeBytes = null,
        approximateSize = false,
        language = language,
    )

    private fun mediaOptions(
        specs: PlatformDownloadSpecs,
        metadata: MediaMetadata,
        language: BotLanguage,
        allowUnknownOriginalSize: Boolean = false,
    ): List<DownloadChoiceOptionSnapshot> = buildList {
        addAll(videoOptions(specs.primary, metadata, language, allowUnknownOriginalSize))
        audioOption(specs.audio, metadata, language)?.let(::add)
        coverOption(specs.primary, metadata, language)?.let(::add)
    }

    private fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan = sources.media(spec.platform).select(spec, selection)

    private fun videoOptions(
        spec: SinglePlan,
        metadata: MediaMetadata,
        language: BotLanguage,
        allowUnknownOriginalSize: Boolean,
    ): List<DownloadChoiceOptionSnapshot> {
        val formats = metadata.formats.orEmpty()
        if (formats.isEmpty()) {
            return fallbackOriginalOption(
                spec = spec,
                metadata = metadata,
                language = language,
                allowUnknownSize = allowUnknownOriginalSize,
            )?.let(::listOf).orEmpty()
        }

        return buildList {
            val original = selectVideo(formats, metadata, targetHeight = null)
            original?.let {
                add(
                    videoOption(
                        spec = spec,
                        key = VIDEO_ORIGINAL_KEY,
                        label = originalLabel(language, it.height),
                        selected = it,
                        language = language,
                    ),
                )
            }
            TARGET_HEIGHTS.forEach { height ->
                selectVideo(formats, metadata, targetHeight = height)?.let { selected ->
                    if (selected != original) {
                        add(
                            videoOption(
                                spec = spec,
                                key = "video_$height",
                                label = "${height}p",
                                selected = selected,
                                language = language,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun selectVideo(
        formats: List<MediaFormat>,
        metadata: MediaMetadata,
        targetHeight: Int?,
    ): SelectedMedia? {
        val videoFormats = formats.filter { it.isVideo() }
        val matching = if (targetHeight == null) {
            val maxHeight = videoFormats.maxOfOrNull { requireNotNull(it.height) } ?: return null
            videoFormats.filter { it.height == maxHeight }
        } else {
            videoFormats.filter { it.height == targetHeight }
        }
        val bestAudio = formats.filter { it.isAudioOnly() }.maxWithOrNull(audioComparator)
        val videoWithAudioComparator = compareBy<MediaFormat> {
            val audioFormat = if (it.hasAudio()) it else bestAudio
            audioFormat?.audioLanguagePreference ?: DEFAULT_AUDIO_LANGUAGE_PREFERENCE
        }.then(videoComparator)
        val video = matching.maxWithOrNull(videoWithAudioComparator) ?: return null
        val audio = bestAudio.takeUnless { video.hasAudio() }

        val videoSize = sizeOf(video, metadata.duration) ?: return null
        val audioSize = audio?.let { sizeOf(it, metadata.duration) }
        if (audio != null && audioSize == null) {
            return null
        }
        val totalSize = runCatching {
            Math.addExact(videoSize.bytes, audioSize?.bytes ?: 0L)
        }.getOrNull() ?: return null
        val videoId = requireNotNull(video.formatId)

        return SelectedMedia(
            videoId = videoId,
            audioId = audio?.formatId,
            height = requireNotNull(video.height),
            sizeBytes = totalSize,
            approximateSize = videoSize.approximate || audioSize?.approximate == true,
        )
    }

    private fun videoOption(
        spec: SinglePlan,
        key: String,
        label: String,
        selected: SelectedMedia,
        language: BotLanguage,
    ): DownloadChoiceOptionSnapshot {
        val selectedSpec = select(spec, MediaSelection.Video(selected.videoId, selected.audioId, key))
        return option(
            spec = selectedSpec,
            key = key,
            label = label,
            sizeBytes = selected.sizeBytes,
            approximateSize = selected.approximateSize,
            language = language,
        )
    }

    private fun fallbackOriginalOption(
        spec: SinglePlan,
        metadata: MediaMetadata,
        language: BotLanguage,
        allowUnknownSize: Boolean,
    ): DownloadChoiceOptionSnapshot? {
        val size = metadata.filesize ?: metadata.filesizeApprox
        if (size == null && !allowUnknownSize) {
            return null
        }
        return option(
            spec = select(spec, MediaSelection.OriginalVideo),
            key = VIDEO_ORIGINAL_KEY,
            label = originalLabel(language, metadata.height),
            sizeBytes = size,
            approximateSize = metadata.filesize == null && metadata.filesizeApprox != null,
            language = language,
        )
    }

    private fun originalLabel(language: BotLanguage, height: Int?): String {
        val label = messages.text(language, MessageKey.CHOICE_ORIGINAL)
        return height?.let { "$label · ${it}p" } ?: label
    }

    private fun audioOption(
        spec: SinglePlan?,
        metadata: MediaMetadata,
        language: BotLanguage,
    ): DownloadChoiceOptionSnapshot? {
        if (spec == null) return null
        val plan = audioUploadPlanner.plan(metadata)
        if (plan !is AudioUploadPlan.Allowed) {
            return null
        }
        val selectedSpec = select(spec, MediaSelection.Audio(plan.audioQuality))
        return option(
            spec = selectedSpec,
            key = AUDIO_KEY,
            label = messages.text(language, MessageKey.CHOICE_AUDIO),
            sizeBytes = plan.estimatedSizeBytes,
            approximateSize = true,
            cacheKeySuffix = ResultKeyFactory.audioSuffix(plan.audioQuality),
            language = language,
        )
    }

    private fun coverOption(
        spec: SinglePlan,
        metadata: MediaMetadata,
        language: BotLanguage,
    ): DownloadChoiceOptionSnapshot? {
        metadata.thumbnail?.takeIf { it.isNotBlank() } ?: return null
        val coverSpec = select(spec, MediaSelection.Cover)
        return option(
            spec = coverSpec,
            key = COVER_KEY,
            label = messages.text(language, MessageKey.CHOICE_COVER),
            sizeBytes = null,
            approximateSize = false,
            cacheKeySuffix = ResultKeyFactory.coverSuffix(),
            language = language,
        )
    }

    private fun option(
        spec: SinglePlan,
        key: String,
        label: String,
        sizeBytes: Long?,
        approximateSize: Boolean,
        cacheKeySuffix: String = ResultKeyFactory.optionSuffix(key, spec.source.presetName),
        language: BotLanguage,
    ): DownloadChoiceOptionSnapshot {
        val tooLarge = sizeBytes != null && !uploadLimits.allows(sizeBytes)
        return DownloadChoiceOptionSnapshot(
            key = key,
            label = label,
            sizeBytes = sizeBytes,
            approximateSize = approximateSize,
            available = !tooLarge,
            unavailableReason = if (tooLarge) {
                messages.text(language, MessageKey.ERROR_TOO_LARGE)
            } else {
                null
            },
            spec = spec.copy(cacheKey = ResultKeyFactory.choice(spec.cacheKey, cacheKeySuffix)),
        )
    }

    private fun sizeOf(format: MediaFormat, duration: BigDecimal?): FormatSize? {
        format.filesize?.let { return FormatSize(it, approximate = false) }
        format.filesizeApprox?.let { return FormatSize(it, approximate = true) }
        val seconds = duration?.takeIf { it > BigDecimal.ZERO } ?: return null
        val bitrate = format.tbr ?: format.vbr ?: format.abr ?: return null
        return FormatSize(estimatedBytes(seconds, bitrate), approximate = true)
    }

    private companion object {
        private const val VIDEO_ORIGINAL_KEY = "video_original"
        private const val AUDIO_KEY = "audio"
        private const val COVER_KEY = "cover"
        private const val DEFAULT_AUDIO_LANGUAGE_PREFERENCE = -1
        private val TARGET_HEIGHTS = listOf(1080, 720, 480, 360)
        private val videoComparator = compareBy<MediaFormat>(
            { it.telegramVideoScore() },
            { it.fps ?: BigDecimal.ZERO },
            { it.vbr ?: it.tbr ?: BigDecimal.ZERO },
        )
        private val audioComparator = compareBy<MediaFormat>(
            { it.audioLanguagePreference ?: DEFAULT_AUDIO_LANGUAGE_PREFERENCE },
            { it.telegramAudioScore() },
            { it.abr ?: it.tbr ?: BigDecimal.ZERO },
        )

        private fun MediaFormat.isVideo(): Boolean {
            return !formatId.isNullOrBlank() && height != null && vcodec.isPresentCodec()
        }

        private fun MediaFormat.isAudioOnly(): Boolean {
            return !formatId.isNullOrBlank() && !vcodec.isPresentCodec() && acodec.isPresentCodec()
        }

        private fun MediaFormat.hasAudio(): Boolean = acodec.isPresentCodec()

        private fun String?.isPresentCodec(): Boolean {
            return !isNullOrBlank() && !equals("none", ignoreCase = true)
        }

        private fun MediaFormat.telegramVideoScore(): Int {
            return (if (ext == "mp4") 2 else 0) +
                (if (vcodec?.startsWith("avc1") == true || vcodec == "h264") 2 else 0) +
                (if (hasAudio()) 1 else 0)
        }

        private fun MediaFormat.telegramAudioScore(): Int {
            return (if (ext == "m4a" || ext == "mp4") 1 else 0) +
                (if (acodec?.startsWith("mp4a") == true || acodec == "aac") 1 else 0)
        }
    }
}

private data class SelectedMedia(
    val videoId: String,
    val audioId: String?,
    val height: Int,
    val sizeBytes: Long,
    val approximateSize: Boolean,
)

private data class FormatSize(
    val bytes: Long,
    val approximate: Boolean,
)
