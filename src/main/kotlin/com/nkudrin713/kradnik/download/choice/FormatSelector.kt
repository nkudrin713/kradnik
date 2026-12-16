package com.nkudrin713.kradnik.download.choice

import com.nkudrin713.kradnik.download.domain.MediaFormat
import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.download.limit.estimatedBytes
import java.math.BigDecimal

internal object FormatSelector {
    fun select(metadata: MediaMetadata, uploadLimits: TelegramUploadLimits): List<SelectedMedia> {
        val formats = metadata.formats.orEmpty()
        val videos = formats.filter { it.isVideo() }.groupBy { requireNotNull(it.height) }
        val highest = videos.keys.maxOrNull() ?: return emptyList()
        val bestAudio = formats.filter { it.isAudioOnly() }.maxWithOrNull(audioComparator)
        val videoWithAudioComparator = compareBy<MediaFormat> {
            val audioFormat = if (it.hasAudio()) it else bestAudio
            audioFormat?.audioLanguagePreference ?: DEFAULT_AUDIO_LANGUAGE_PREFERENCE
        }.then(videoComparator)
        return (listOf(highest) + TARGET_HEIGHTS).distinct().mapNotNull { height ->
            val matching = videos[height] ?: return@mapNotNull null
            val candidates = matching.sortedWith(videoWithAudioComparator.reversed()).mapNotNull { video ->
                selectedMedia(video, bestAudio.takeUnless { video.hasAudio() }, metadata.duration, height == highest)
            }
            candidates.firstOrNull { uploadLimits.allows(it.sizeBytes) } ?: candidates.firstOrNull()
        }
    }

    private fun selectedMedia(video: MediaFormat, audio: MediaFormat?, duration: BigDecimal?, original: Boolean): SelectedMedia? {
        val videoSize = sizeOf(video, duration) ?: return null
        val audioSize = audio?.let { sizeOf(it, duration) }
        if (audio != null && audioSize == null) {
            return null
        }
        val totalSize = runCatching {
            Math.addExact(videoSize.bytes, audioSize?.bytes ?: 0L)
        }.getOrNull() ?: return null
        val videoId = requireNotNull(video.formatId)

        return SelectedMedia(
            original = original,
            videoId = videoId,
            audioId = audio?.formatId,
            height = requireNotNull(video.height),
            sizeBytes = totalSize,
            approximateSize = videoSize.approximate || audioSize?.approximate == true,
        )
    }

    private fun sizeOf(format: MediaFormat, duration: BigDecimal?): FormatSize? {
        format.filesize?.let { return FormatSize(it, approximate = false) }
        format.filesizeApprox?.let { return FormatSize(it, approximate = true) }
        val seconds = duration?.takeIf { it > BigDecimal.ZERO } ?: return null
        val bitrate = format.tbr ?: format.vbr ?: format.abr ?: return null
        return FormatSize(estimatedBytes(seconds, bitrate), approximate = true)
    }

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

internal data class SelectedMedia(
    val original: Boolean,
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
