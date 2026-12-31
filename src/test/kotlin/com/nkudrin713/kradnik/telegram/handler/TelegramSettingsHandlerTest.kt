package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreference
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceRepository
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals

class TelegramSettingsHandlerTest {
    @Test
    fun updatesThePrivateKeyboardAndPreservesIndependentPreferences() {
        val repository = mockk<TelegramUserPreferenceRepository>()
        val current = TelegramUserPreference(7, BotLanguage.RU)
        every { repository.findById(7) } returns Optional.of(current)
        every { repository.save(any<TelegramUserPreference>()) } returns current
        val preferences = TelegramUserPreferenceService(repository)
        val sender = mockk<TelegramSender>(relaxed = true)
        val messages = telegramMessages()
        val languages = TelegramLanguageSelector(preferences, messages, sender, mockk(relaxed = true))
        val settings = TelegramSettingsHandler(preferences, sender, languages, messages)
        val address = MessageAddress.Chat(7, 1)
        val context = CallbackContext("id", 7, 42, address)
        settings.handle(context, "modes")
        verify {
            sender.editMessage(
                address,
                any(),
                match {
                    val buttons = it.inlineKeyboard().flatMap { row -> row.toList() }
                    buttons.first().text.orEmpty().startsWith("✓") && DownloadMode.entries.all { mode -> buttons.any { button -> button.callbackData == "settings:${mode.name}" } }
                },
            )
        }
        settings.handle(context, "VIDEO_720")
        settings.handle(context, "on")
        settings.handle(context, "language")
        settings.handle(context, "lang:en")
        settings.handle(context.copy(userId = 8), "off")
        settings.handle(context, "INVALID")
        assertEquals(DownloadMode.VIDEO_720, current.downloadMode)
        assertEquals(true, current.subtitlesEnabled)
        assertEquals(BotLanguage.EN, current.language)
        verify(exactly = 3) { repository.save(current) }
        verify { sender.editMessage(address, "⚙️ Settings", match { it.inlineKeyboard().first().single().text.orEmpty().endsWith("720p") }) }
    }
}
