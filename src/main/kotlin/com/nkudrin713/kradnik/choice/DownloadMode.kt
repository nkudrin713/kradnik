package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.SinglePlan

enum class DownloadMode(val maxHeight: Int? = null) {
    ASK,
    BEST_VIDEO,
    VIDEO_1080(1080),
    VIDEO_720(720),
    VIDEO_480(480),
    VIDEO_360(360),
    AUDIO,
    COVER,
    POST,
    ;

    fun resolve(options: List<DownloadChoiceOptionSnapshot>): DownloadChoiceOptionSnapshot? {
        if (this == ASK) return null
        val available = options.filter { it.available && it.spec is SinglePlan }
        return when (this) {
            AUDIO -> available.firstOrNull { it.key == "audio" }

            COVER -> available.firstOrNull { it.key == "cover" }

            POST -> available.firstOrNull { it.key == "post" }

            else -> available.filter {
                it.spec.outputType == OutputType.VIDEO && it.key.startsWith("video_") &&
                    (maxHeight == null || (it.height != null && it.height in 1..maxHeight))
            }.maxByOrNull { it.height ?: 0 }
        }
    }
}
