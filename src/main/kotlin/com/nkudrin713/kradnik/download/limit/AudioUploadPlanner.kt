package com.nkudrin713.kradnik.download.limit

import com.nkudrin713.kradnik.download.domain.MediaMetadata
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Estimates output size from source duration and selects the highest configured bitrate below
 * [TelegramUploadLimits] with a safety margin. [DownloadChoicePlanner][com.nkudrin713.kradnik.download.choice.DownloadChoicePlanner]
 * uses the estimate for menu options, and [DownloadPreflightService] applies the selected quality before download.
 */
@Component
class AudioUploadPlanner(
    private val uploadLimits: TelegramUploadLimits,
) {
    fun plan(metadata: MediaMetadata): AudioUploadPlan {
        val durationSeconds = metadata.duration?.takeIf { it > BigDecimal.ZERO }
            ?: return AudioUploadPlan.Unavailable

        val target = uploadLimits.maxUploadBytes * TARGET_SIZE_NUMERATOR / TARGET_SIZE_DENOMINATOR
        for (bitrate in ALLOWED_BITRATES_KBPS) {
            val bytes = estimatedBytes(durationSeconds, bitrate.toBigDecimal())
            if (bytes <= target) return AudioUploadPlan.Allowed("${bitrate}K", bytes)
        }
        return AudioUploadPlan.Rejected(
            reason = "Selected audio is too long for Telegram: " +
                "minQuality=${MIN_AUDIO_QUALITY}, limitMb=${formatMegabytes(uploadLimits.maxUploadBytes)}",
        )
    }

    private companion object {
        private const val TARGET_SIZE_NUMERATOR = 14L
        private const val TARGET_SIZE_DENOMINATOR = 15L
        private const val MIN_AUDIO_QUALITY = "32K"
        private val ALLOWED_BITRATES_KBPS = listOf(128L, 96L, 80L, 64L, 48L, 40L, 32L)
    }
}

sealed interface AudioUploadPlan {
    data class Allowed(
        val audioQuality: String,
        val estimatedSizeBytes: Long,
    ) : AudioUploadPlan

    data class Rejected(
        val reason: String,
    ) : AudioUploadPlan

    data object Unavailable : AudioUploadPlan
}
