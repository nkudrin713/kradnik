package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.download.AudioUploadPlan
import com.nkudrin713.kradnik.download.AudioUploadPlanner
import com.nkudrin713.kradnik.download.ResultKeyFactory
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.download.video.SubtitlePolicy
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.source.MediaSelection
import com.nkudrin713.kradnik.source.PlatformDownloadSpecs
import com.nkudrin713.kradnik.source.PostOptions
import com.nkudrin713.kradnik.source.PreparedPostSource
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourceRegistry
import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
class MediaChoiceBuilder(
    private val audioUploadPlanner: AudioUploadPlanner,
    private val uploadLimits: TelegramUploadLimits,
    private val messages: Messages,
    private val sources: SourceRegistry,
    private val subtitlePolicy: SubtitlePolicy = SubtitlePolicy(),
) {
    fun options(specs: PlatformDownloadSpecs, prepared: PreparedSource, language: BotLanguage): List<DownloadChoiceOptionSnapshot> {
        val spec = specs.primary
        val metadata = prepared.metadata
        if (prepared !is PreparedPostSource) return mediaOptions(specs, metadata, language)

        return when (prepared.options) {
            PostOptions.POST_ONLY -> listOf(postOption(spec, prepared.post.text, language))

            PostOptions.POST_AND_MEDIA -> listOf(postOption(spec, prepared.post.text, language)) +
                mediaOptions(specs, metadata, language, allowUnknownOriginalSize = true)

            PostOptions.VIDEO_ONLY -> videoOptions(spec, metadata, language, allowUnknownOriginalSize = true).ifEmpty {
                listOf(option(spec, VIDEO_ORIGINAL_KEY, messages.text(language, MessageKey.CHOICE_ORIGINAL), null, false, language = language, videoDuration = metadata.duration))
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
        if (metadata.formats.isNullOrEmpty()) {
            return fallbackOriginalOption(
                spec = spec,
                metadata = metadata,
                language = language,
                allowUnknownSize = allowUnknownOriginalSize,
            )?.let(::listOf).orEmpty()
        }

        return FormatSelector.select(metadata, uploadLimits).map { selected ->
            val key = if (selected.original) VIDEO_ORIGINAL_KEY else "video_${selected.height}"
            option(
                spec = select(spec, MediaSelection.Video(selected.videoId, selected.audioId, key)),
                key = key,
                label = if (selected.original) originalLabel(language, selected.height) else "${selected.height}p",
                sizeBytes = selected.sizeBytes,
                approximateSize = selected.approximateSize,
                videoDuration = metadata.duration,
                language = language,
            )
        }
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
            videoDuration = metadata.duration,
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
        videoDuration: BigDecimal? = null,
    ): DownloadChoiceOptionSnapshot {
        val tooLarge = sizeBytes != null && !uploadLimits.allows(sizeBytes)
        return DownloadChoiceOptionSnapshot(
            key = key,
            label = label,
            supportsSubtitles = subtitlePolicy.allows(videoDuration),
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

    private companion object {
        private const val VIDEO_ORIGINAL_KEY = "video_original"
        private const val AUDIO_KEY = "audio"
        private const val COVER_KEY = "cover"
    }
}
