package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.download.choice.DownloadChoiceMediaInfo
import com.nkudrin713.kradnik.download.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TelegramDownloadChoiceViewTest {
    private val view = TelegramDownloadChoiceView(telegramMessages())

    @Test
    fun hidesUnavailableOptionsWithoutMentioningThem() {
        val audio = option("audio", "Все 100 в ZIP", null, approximate = true)
        val archive = audio.copy(
            key = "playlist_first_zip",
            available = false,
            spec = PlaylistPlan(audio.spec.source, audio.spec.cacheKey, emptyList(), deliveryMode = PlaylistDeliveryMode.ZIP),
        )
        val keyboard = view.keyboard(UUID.randomUUID(), listOf(audio, archive), BotLanguage.RU).inlineKeyboard()
        assertEquals(listOf("🎧 Все 100 в ZIP", "✖️ Отмена"), keyboard.map { it.single().text })
        assertEquals(listOf(null, "danger"), keyboard.map { it.single().style })
        assertEquals("audio", DownloadChoiceCallback.parse(requireNotNull(keyboard[0][0].callbackData))?.optionKey)
        val playlistInfo = DownloadChoiceMediaInfo(title = "Playlist", durationSeconds = null, playlistCount = 100)
        assertEquals("Playlist\nДорожек: 100", view.text(playlistInfo, BotLanguage.RU))
    }

    @Test
    fun createsPlainEscapedTitleAndNonClickableDuration() {
        val actual = view.text(
            DownloadChoiceMediaInfo(
                title = "Title & more",
                durationSeconds = 3_723,
            ),
            BotLanguage.RU,
        )

        assertEquals(
            """
                Title &amp; more
                Длительность: 1:02:03
            """.trimIndent(),
            actual,
        )
    }

    @Test
    fun usesFallbackWhenTitleIsMissing() {
        val actual = view.text(
            DownloadChoiceMediaInfo(
                title = null,
                durationSeconds = null,
            ),
            BotLanguage.RU,
        )

        assertEquals(telegramMessages().text(BotLanguage.RU, MessageKey.CHOICE_TITLE_UNAVAILABLE), actual)
    }

    @Test
    fun showsInstagramTitleAndAuthorAsPlainText() {
        val actual = view.text(
            DownloadChoiceMediaInfo(
                title = "Video <title>",
                durationSeconds = 120,
                authorUsername = "@owner",
            ),
            BotLanguage.RU,
        )

        assertEquals("Video &lt;title&gt;\n@owner", actual)
    }

    @Test
    fun checkboxChangesOnlyVideoCallbacks() {
        val token = UUID.randomUUID()
        val video = option("video_720", "720p", 12345, false).copy(supportsSubtitles = true)
        val options = listOf(video, option("audio", "Audio", 123, false))
        val off = view.keyboard(token, options, BotLanguage.RU).inlineKeyboard()
        val on = view.keyboard(token, options, BotLanguage.RU, subtitles = true).inlineKeyboard()
        assertEquals("☐ Субтитры", off[2].single().text)
        assertEquals("☑ Субтитры", on[2].single().text)
        assertEquals("dl:$token:sub_video_720", on[0].single().callbackData)
        assertEquals(off[1].single().callbackData, on[1].single().callbackData)
        assertEquals("dl:$token:subs_off", on[2].single().callbackData)
    }

    @Test
    fun createsOneRowPerOptionWithFormattedSizes() {
        val token = UUID.randomUUID()
        val keyboard = view.keyboard(
            sessionToken = token,
            options = listOf(
                option("video_original", "Оригинал", 1_420_000_000, approximate = true),
                option("video_720", "720p", 460_000_000, approximate = false),
                option("audio", "Только звук", 24_500_000, approximate = true),
                option("cover", "Обложка", null, approximate = false),
            ),
            language = BotLanguage.RU,
        ).inlineKeyboard()

        val englishKeyboard = view.keyboard(
            sessionToken = token,
            options = listOf(option("video_original", "Original", 1_420_000_000, approximate = true)),
            language = BotLanguage.EN,
        ).inlineKeyboard()

        assertEquals(
            listOf(
                "🎬 Оригинал · ≈ 1,42 ГБ",
                "🎬 720p · 460 МБ",
                "🎧 Только звук · ≈ 24,5 МБ",
                "🖼 Обложка",
                "✖️ Отмена",
            ),
            keyboard.map { it.single().text },
        )
        assertEquals(listOf(null, null, null, null, "danger"), keyboard.map { it.single().style })
        assertEquals(listOf("🎬 Original · ≈ 1.42 GB", "✖️ Cancel"), englishKeyboard.map { it.single().text })
        assertEquals(
            listOf("video_original", "video_720", "audio", "cover", "cancel"),
            keyboard.map { DownloadChoiceCallback.parse(requireNotNull(it.single().callbackData))?.optionKey },
        )
    }

    @Test
    fun parsesValidCallbackAndRejectsInvalidOne() {
        val token = UUID.randomUUID()
        val encoded = DownloadChoiceCallback.encode(token, "audio")

        assertEquals(DownloadChoiceCallback(token, "audio"), DownloadChoiceCallback.parse(encoded))
        assertEquals(null, DownloadChoiceCallback.parse("dl:invalid:audio"))
        assertEquals(null, DownloadChoiceCallback.parse("mode:audio"))
    }

    @Test
    fun rejectsCallbackLongerThanTelegramLimit() {
        assertFailsWith<IllegalArgumentException> {
            DownloadChoiceCallback.encode(UUID.randomUUID(), "x".repeat(40))
        }
    }

    private fun option(
        key: String,
        label: String,
        size: Long?,
        approximate: Boolean,
    ): DownloadChoiceOptionSnapshot {
        return DownloadChoiceOptionSnapshot(
            key = key,
            label = label,
            sizeBytes = size,
            approximateSize = approximate,
            available = true,
            unavailableReason = null,
            spec = SinglePlan(
                source = SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, URL, URL), key, ExtractorSettings("best")),
                cacheKey = "cache:$key",
                outputType = when (key) {
                    "audio" -> OutputType.AUDIO
                    "cover" -> OutputType.COVER
                    else -> OutputType.VIDEO
                },
            ),
        )
    }

    private companion object {
        private const val URL = "https://example.com/video"
    }
}
