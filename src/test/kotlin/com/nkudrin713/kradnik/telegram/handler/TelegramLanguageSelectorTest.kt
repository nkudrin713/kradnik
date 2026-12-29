package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.config.TelegramCommandsInitializer
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals

class TelegramLanguageSelectorTest {
    private val preferenceService: TelegramUserPreferenceService = mockk()
    private val telegramSender: TelegramSender = mockk()
    private val commands: TelegramCommandsInitializer = mockk(relaxUnitFun = true)
    private val selector = TelegramLanguageSelector(
        preferenceService = preferenceService,
        messages = telegramMessages(),
        telegramSender = telegramSender,
        commands = commands,
    )

    @Test
    fun showsPromptWithAllLanguageButtons() {
        val text = slot<String>()
        val keyboard = slot<InlineKeyboardMarkup>()
        every { telegramSender.sendMessage(100, capture(text), capture(keyboard)) } just runs

        selector.show(100)

        assertEquals("Please choose your language:\nПожалуйста, выберите язык:\nДу ю спик инглиш?", text.captured)
        assertEquals(
            listOf("English", "Русский", "Свойский"),
            keyboard.captured.inlineKeyboard().single().map { it.text },
        )
        assertEquals(
            listOf("lang:en", "lang:ru", "lang:ru-informal"),
            keyboard.captured.inlineKeyboard().single().map { it.callbackData },
        )
    }

    @Test
    fun savesInformalLanguageAndUsesItsConfirmation() {
        every { preferenceService.selectLanguage(300, BotLanguage.RU_INFORMAL) } just runs
        every { telegramSender.answerCallback("callback-id", "Свойский", false) } just runs
        every { telegramSender.editMessage(MessageAddress.Chat(100, 500), any(), any()) } just runs

        selector.handle(context, BotLanguage.RU_INFORMAL)

        verify(exactly = 1) { telegramSender.answerCallback("callback-id", any(), false) }
        verify { preferenceService.selectLanguage(300, BotLanguage.RU_INFORMAL) }
        verify { commands.setChatLanguage(300, BotLanguage.RU_INFORMAL) }
        verify { telegramSender.editMessage(MessageAddress.Chat(100, 500), "✅ Наш человек. Кидай ссылку", any()) }
    }

    @Test
    fun savesSelectedLanguageAndReplacesPicker() {
        every { preferenceService.selectLanguage(300, BotLanguage.RU) } just runs
        every { telegramSender.answerCallback("callback-id", "Русский", false) } just runs
        every { telegramSender.editMessage(MessageAddress.Chat(100, 500), any(), any()) } just runs

        selector.handle(context, BotLanguage.RU)

        verify(exactly = 1) { telegramSender.answerCallback("callback-id", any(), false) }
        verify { preferenceService.selectLanguage(300, BotLanguage.RU) }
        verify { commands.setChatLanguage(300, BotLanguage.RU) }
        verify { telegramSender.editMessage(MessageAddress.Chat(100, 500), "✅ Выбран русский язык. Пришли ссылку на медиа.", any()) }
    }

    private val context = CallbackContext("callback-id", 300, 500, MessageAddress.Chat(100, 500))
}
