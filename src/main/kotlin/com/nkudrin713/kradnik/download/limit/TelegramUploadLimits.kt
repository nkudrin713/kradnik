package com.nkudrin713.kradnik.download.limit

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

private val BYTES_PER_KILOBIT = BigDecimal.valueOf(1000L / 8)

internal fun estimatedBytes(seconds: BigDecimal, kbps: BigDecimal): Long = (seconds * kbps * BYTES_PER_KILOBIT)
    .setScale(0, RoundingMode.CEILING)
    .min(BigDecimal.valueOf(Long.MAX_VALUE))
    .toLong()

internal fun formatMegabytes(bytes: Long): String = String.format(Locale.US, "%.2f", bytes / (1024.0 * 1024.0))

data class TelegramUploadLimits(
    val maxUploadBytes: Long,
    val localMode: Boolean = false,
) {
    init {
        require(maxUploadBytes in 1..LOCAL_MAX_UPLOAD_BYTES) {
            "maxUploadBytes must be between 1 and $LOCAL_MAX_UPLOAD_BYTES"
        }
    }

    val maxCoverBytes: Long get() = minOf(maxUploadBytes, 20_000_000L)

    fun allows(bytes: Long): Boolean = bytes <= maxUploadBytes

    companion object {
        const val MAX_PHOTO_BYTES = 10_000_000L
        const val CLOUD_MAX_UPLOAD_BYTES = 45L * 1024L * 1024L
        const val LOCAL_MAX_UPLOAD_BYTES = 2_000_000_000L
    }
}
