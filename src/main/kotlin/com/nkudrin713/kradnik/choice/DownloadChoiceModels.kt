package com.nkudrin713.kradnik.choice

import com.fasterxml.jackson.annotation.JsonInclude
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadPlan
import com.nkudrin713.kradnik.source.DownloadPlatform

data class DownloadChoicePlan(
    val mediaInfo: DownloadChoiceMediaInfo,
    val options: List<DownloadChoiceOptionSnapshot>,
)

data class DownloadChoiceMediaInfo(
    val title: String?,
    val durationSeconds: Long?,
    val authorUsername: String? = null,
    val playlistCount: Int? = null,
    val estimatedSizeBytes: Long? = null,
    val audioBitrateKbps: Long? = null,
)

data class DownloadChoiceOptionSnapshot(
    val key: String,
    val label: String,
    val sizeBytes: Long?,
    val approximateSize: Boolean,
    val available: Boolean,
    val unavailableReason: String?,
    val spec: DownloadPlan,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val supportsSubtitles: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val height: Int? = null,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val automatic: Boolean = false,
)

class DownloadChoicePlanningException(val platform: DownloadPlatform, cause: DownloadFailure? = null) : RuntimeException(cause?.message ?: "No download options", cause) {
    val reason = cause?.reason
}

const val SUBTITLE_PREFIX = "sub_"
const val SUBTITLES_ON = "subs_on"
const val SUBTITLES_OFF = "subs_off"
const val CANCEL_OPTION_KEY = "cancel"
const val REPEAT_LAST_OPTION_KEY = "repeat"
