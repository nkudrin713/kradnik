package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreference
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.pengrad.telegrambot.model.request.InlineKeyboardButton
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import org.springframework.stereotype.Component

internal const val SETTINGS_PREFIX = "settings"

@Component
class TelegramSettingsHandler(
    private val preferences: TelegramUserPreferenceService,
    private val sender: TelegramSender,
    private val languages: TelegramLanguageSelector,
    private val messages: Messages,
) {
    fun show(chatId: Long, preference: TelegramUserPreference) {
        sender.sendMessage(chatId, messages.text(preference.language, MessageKey.SETTINGS), keyboard(preference))
    }

    fun handle(context: CallbackContext, action: String) {
        val address = context.address as? MessageAddress.Chat ?: return
        val user = context.userId
        if (address.chatId != user) return
        sender.answerCallback(context.id)
        when (action) {
            "language" -> {
                val language = preferences.resolveLanguage(user)
                val keyboard = languages.keyboard("$SETTINGS_PREFIX:lang")
                keyboard.addRow(InlineKeyboardButton(messages.text(language, MessageKey.SETTINGS_BACK)).callbackData("$SETTINGS_PREFIX:back"))
                return sender.editMessage(address, messages.text(language, MessageKey.LANGUAGE_PROMPT), keyboard)
            }

            "on", "off" -> preferences.selectSubtitles(user, action == "on")

            "modes", "back" -> Unit

            else -> {
                val language = parseLanguageCallback(action)
                if (language != null) {
                    languages.select(user, language)
                } else {
                    preferences.selectMode(user, DownloadMode.entries.firstOrNull { it.name == action } ?: return)
                }
            }
        }
        val current = preferences.preferences(user) ?: TelegramUserPreference(user)
        val title = if (action == "modes") MessageKey.SETTINGS_MODES else MessageKey.SETTINGS
        sender.editMessage(address, messages.text(current.language, title), keyboard(current, action == "modes"))
    }

    private fun keyboard(current: TelegramUserPreference, modes: Boolean = false): InlineKeyboardMarkup {
        fun text(key: MessageKey) = messages.text(current.language, key)
        fun button(label: String, action: String) = InlineKeyboardButton(label).callbackData("$SETTINGS_PREFIX:$action")
        fun label(mode: DownloadMode) = when (mode) {
            DownloadMode.ASK -> text(MessageKey.SETTINGS_ASK)
            DownloadMode.BEST_VIDEO -> text(MessageKey.SETTINGS_BEST)
            DownloadMode.AUDIO -> "🎧 MP3"
            DownloadMode.COVER -> "🖼 " + text(MessageKey.CHOICE_COVER)
            DownloadMode.POST -> "📝 " + text(MessageKey.CHOICE_POST)
            else -> "${mode.maxHeight}p"
        }
        fun modeButton(mode: DownloadMode) = button((if (mode == current.downloadMode) "✓ " else "") + label(mode), mode.name)
        if (modes) {
            return InlineKeyboardMarkup(
                arrayOf(modeButton(DownloadMode.ASK)),
                arrayOf(modeButton(DownloadMode.BEST_VIDEO)),
                arrayOf(modeButton(DownloadMode.VIDEO_1080), modeButton(DownloadMode.VIDEO_720)),
                arrayOf(modeButton(DownloadMode.VIDEO_480), modeButton(DownloadMode.VIDEO_360)),
                arrayOf(modeButton(DownloadMode.AUDIO)),
                arrayOf(modeButton(DownloadMode.COVER)),
                arrayOf(modeButton(DownloadMode.POST)),
                arrayOf(button(text(MessageKey.SETTINGS_BACK), "back")),
            )
        }
        val subs = current.subtitlesEnabled
        return InlineKeyboardMarkup(
            arrayOf(button(text(MessageKey.SETTINGS_MODE) + " · " + label(current.downloadMode), "modes")),
            arrayOf(button(text(if (subs) MessageKey.SUBTITLES_ON else MessageKey.SUBTITLES_OFF), if (subs) "off" else "on")),
            arrayOf(button("🌐 " + text(MessageKey.LANGUAGE_NAME), "language")),
        )
    }
}
