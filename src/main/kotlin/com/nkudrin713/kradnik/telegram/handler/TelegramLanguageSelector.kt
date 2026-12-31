package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.config.TelegramCommandsInitializer
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.pengrad.telegrambot.model.request.InlineKeyboardButton
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import org.springframework.stereotype.Component

internal const val LANGUAGE_CALLBACK_PREFIX = "lang"

@Component
class TelegramLanguageSelector(
    private val preferenceService: TelegramUserPreferenceService,
    private val messages: Messages,
    private val telegramSender: TelegramSender,
    private val commands: TelegramCommandsInitializer,
) {
    fun show(chatId: Long) {
        telegramSender.sendMessage(
            chatId = chatId,
            text = BotLanguage.entries.joinToString("\n") { language ->
                messages.text(language, MessageKey.LANGUAGE_PROMPT)
            },
            keyboard = keyboard(),
        )
    }

    fun select(userId: Long, language: BotLanguage) {
        preferenceService.selectLanguage(userId, language)
        commands.setChatLanguage(userId, language)
    }

    fun handle(context: CallbackContext, language: BotLanguage) {
        select(context.userId, language)
        telegramSender.answerCallback(
            callbackQueryId = context.id,
            text = messages.text(language, MessageKey.LANGUAGE_NAME),
        )
        (context.address as? MessageAddress.Chat)?.let { message ->
            telegramSender.editMessage(
                address = message,
                text = messages.text(language, MessageKey.LANGUAGE_SELECTED),
                keyboard = InlineKeyboardMarkup(),
            )
        }
    }

    fun keyboard(prefix: String = LANGUAGE_CALLBACK_PREFIX): InlineKeyboardMarkup {
        val buttons = BotLanguage.entries.map { language ->
            InlineKeyboardButton(messages.text(language, MessageKey.LANGUAGE_NAME))
                .callbackData("$prefix:${language.code}")
                .style("success")
        }.toTypedArray()
        return InlineKeyboardMarkup(buttons)
    }
}

internal fun parseLanguageCallback(value: String?): BotLanguage? {
    val parts = value?.split(':', limit = 2) ?: return null
    if (parts.size != 2 || parts[0] != LANGUAGE_CALLBACK_PREFIX) {
        return null
    }
    return BotLanguage.fromCode(parts[1])
}
