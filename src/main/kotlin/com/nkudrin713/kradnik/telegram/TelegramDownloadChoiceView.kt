package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.download.choice.CANCEL_OPTION_KEY
import com.nkudrin713.kradnik.download.choice.DownloadChoiceMediaInfo
import com.nkudrin713.kradnik.download.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.download.choice.SUBTITLES_OFF
import com.nkudrin713.kradnik.download.choice.SUBTITLES_ON
import com.nkudrin713.kradnik.download.choice.SUBTITLE_PREFIX
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.pengrad.telegrambot.model.request.InlineKeyboardButton
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.util.UUID

internal const val DOWNLOAD_CALLBACK_PREFIX = "dl"
private const val MAX_CALLBACK_BYTES = 64

@Component
class TelegramDownloadChoiceView(
    private val messages: Messages,
) {
    fun text(mediaInfo: DownloadChoiceMediaInfo, language: BotLanguage = BotLanguage.EN): String {
        if (mediaInfo.playlistCount != null) {
            val lines = buildList {
                add(
                    mediaInfo.title?.takeIf(String::isNotBlank)
                        ?: messages.text(language, MessageKey.CHOICE_TITLE_UNAVAILABLE),
                )
                add(messages.text(language, MessageKey.PLAYLIST_TRACK_COUNT, mediaInfo.playlistCount))
                mediaInfo.durationSeconds?.let {
                    add(messages.text(language, MessageKey.PLAYLIST_TOTAL_DURATION, formatDuration(it)))
                }
                val bitrate = mediaInfo.audioBitrateKbps
                val size = mediaInfo.estimatedSizeBytes
                if (bitrate != null && size != null) {
                    add(
                        messages.text(
                            language,
                            MessageKey.PLAYLIST_AUDIO_FORMAT,
                            bitrate,
                            formatSize(size, language),
                        ),
                    )
                }
                if (bitrate != null && size == null) add(messages.text(language, MessageKey.PLAYLIST_SIZE_UNKNOWN, bitrate))
            }
            return lines.joinToString("\n").escapeHtml()
        }
        val videoInfo = buildList {
            add(
                mediaInfo.title?.takeIf { it.isNotBlank() }
                    ?: messages.text(language, MessageKey.CHOICE_TITLE_UNAVAILABLE),
            )
            val authorUsername = mediaInfo.authorUsername
                ?.trim()
                ?.removePrefix("@")
                ?.takeIf(String::isNotBlank)
            if (authorUsername != null) {
                add("@$authorUsername")
            } else {
                mediaInfo.durationSeconds?.let {
                    add(messages.text(language, MessageKey.CHOICE_DURATION, formatDuration(it)))
                }
            }
        }
        return videoInfo.joinToString("\n").escapeHtml()
    }

    fun keyboard(
        sessionToken: UUID,
        options: List<DownloadChoiceOptionSnapshot>,
        language: BotLanguage = BotLanguage.EN,
        subtitles: Boolean = false,
    ): InlineKeyboardMarkup {
        val rows = options.filter { it.available }.map { option ->
            val enabled = subtitles && option.supportsSubtitles
            val key = if (enabled) SUBTITLE_PREFIX + option.key else option.key
            arrayOf(
                InlineKeyboardButton(if (enabled) "🎬 ${option.label}" else buttonText(option, language))
                    .callbackData(DownloadChoiceCallback.encode(sessionToken, key)),
            )
        }.toMutableList()
        if (options.any { it.available && it.supportsSubtitles }) {
            val label = if (subtitles) MessageKey.SUBTITLES_ON else MessageKey.SUBTITLES_OFF
            val target = if (subtitles) SUBTITLES_OFF else SUBTITLES_ON
            rows.add(arrayOf(InlineKeyboardButton(messages.text(language, label)).callbackData(DownloadChoiceCallback.encode(sessionToken, target))))
        }
        rows.add(
            arrayOf(
                InlineKeyboardButton(messages.text(language, MessageKey.ACTION_CANCEL))
                    .callbackData(DownloadChoiceCallback.encode(sessionToken, CANCEL_OPTION_KEY))
                    .style("danger"),
            ),
        )
        return InlineKeyboardMarkup(*rows.toTypedArray())
    }

    private fun buttonText(option: DownloadChoiceOptionSnapshot, language: BotLanguage): String {
        val icon = if ((option.spec as? PlaylistPlan)?.deliveryMode == PlaylistDeliveryMode.ZIP) "📦" else option.spec.outputType.icon
        val label = "$icon ${option.label}"
        val size = option.sizeBytes
        val prefix = if (option.approximateSize) "≈ " else ""
        return if (size == null) label else "$label · $prefix${formatSize(size, language)}"
    }

    private fun formatSize(bytes: Long, language: BotLanguage): String {
        val gigabytes = bytes >= BYTES_IN_GIGABYTE
        val value = if (gigabytes) bytes / BYTES_IN_GIGABYTE else bytes / BYTES_IN_MEGABYTE
        val pattern = if (value >= 100) {
            "%.0f"
        } else if (value >= 10) {
            "%.1f"
        } else {
            "%.2f"
        }
        val unit = messages.text(
            language,
            if (gigabytes) MessageKey.CHOICE_SIZE_GB else MessageKey.CHOICE_SIZE_MB,
        )
        return "$pattern $unit".format(language.locale, value)
    }

    private fun formatDuration(totalSeconds: Long): String {
        val hours = totalSeconds / SECONDS_IN_HOUR
        val minutes = totalSeconds % SECONDS_IN_HOUR / SECONDS_IN_MINUTE
        val seconds = totalSeconds % SECONDS_IN_MINUTE
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    private fun String.escapeHtml(): String {
        return replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }

    private companion object {
        private const val SECONDS_IN_MINUTE = 60L
        private const val SECONDS_IN_HOUR = 60L * SECONDS_IN_MINUTE
        private const val BYTES_IN_MEGABYTE = 1_000_000.0
        private const val BYTES_IN_GIGABYTE = 1_000_000_000.0
        private val OutputType.icon: String
            get() = when (this) {
                OutputType.VIDEO -> "🎬"
                OutputType.AUDIO -> "🎧"
                OutputType.COVER -> "🖼"
                OutputType.IMAGES, OutputType.POST -> "🖼"
            }
    }
}

data class DownloadChoiceCallback(
    val sessionToken: UUID,
    val optionKey: String,
) {
    companion object {
        fun encode(sessionToken: UUID, optionKey: String): String {
            val value = "$DOWNLOAD_CALLBACK_PREFIX:$sessionToken:$optionKey"
            require(value.toByteArray(StandardCharsets.UTF_8).size <= MAX_CALLBACK_BYTES) {
                "Download callback exceeds Telegram limit"
            }
            return value
        }

        fun parse(value: String): DownloadChoiceCallback? {
            val parts = value.split(':', limit = 3)
            if (parts.size != 3 || parts[0] != DOWNLOAD_CALLBACK_PREFIX || parts[2].isBlank()) {
                return null
            }
            val token = runCatching { UUID.fromString(parts[1]) }.getOrNull() ?: return null
            return DownloadChoiceCallback(
                sessionToken = token,
                optionKey = parts[2],
            )
        }
    }
}
