package com.nkudrin713.kradnik.transcription

import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Chat
import com.pengrad.telegrambot.model.ChatMember
import com.pengrad.telegrambot.model.ChatMemberUpdated
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.User
import com.pengrad.telegrambot.model.request.InlineKeyboardButton
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup
import com.pengrad.telegrambot.request.AnswerCallbackQuery
import com.pengrad.telegrambot.request.EditMessageText
import com.pengrad.telegrambot.request.GetChatAdministrators
import com.pengrad.telegrambot.request.GetChatMember
import com.pengrad.telegrambot.request.GetMe
import com.pengrad.telegrambot.request.SendMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Instant

private fun Chat.group() = type() == Chat.Type.group || type() == Chat.Type.supergroup

private fun ChatMember.present() = when (status()) {
    ChatMember.Status.left, ChatMember.Status.kicked -> false
    ChatMember.Status.restricted -> isMember() == true
    else -> true
}

private fun User.locale() = if (languageCode() == "ru") BotLanguage.RU else BotLanguage.EN

internal fun Message.recording(): Recording? {
    if (!chat().group() || isAutomaticForward() == true || audio() != null || document() != null || video() != null) return null
    if (senderChat()?.let { it.id() != chat().id() } ?: (from()?.isBot() != false)) return null
    val voice = voice()
    val circle = videoNote()
    if ((voice == null) == (circle == null)) return null
    if ((voice?.duration() ?: circle?.duration() ?: 0) > 600 || (voice?.fileSize() ?: circle?.fileSize() ?: 0L) > MAX_INPUT) return null
    val id = voice?.fileId() ?: circle?.fileId() ?: return null
    return Recording(
        chat().id(),
        messageId(),
        messageThreadId()?.takeIf { isTopicMessage() == true },
        id,
        if (voice != null) "voice" else "video_notes",
        hasProtectedContent() == true,
        from()?.locale() ?: BotLanguage.EN,
    )
}

@Component
class GroupTranscriptionHandler(
    private val store: TranscriptionStore,
    private val api: TelegramApiClient,
    private val config: TelegramBotProperties,
    private val messages: Messages,
) {
    private val commands = setOf("/settings", "/start", "/language", "/legal", "/donate", "/help")
    private val log = LoggerFactory.getLogger(javaClass)
    private val botId get() = config.token.substringBefore(':').toLong()
    private var username: String? = null

    fun onPollingStart() {
        if (!config.transcription) store.cancelPending()
    }

    fun groupText(message: Message): String? {
        val text = message.text().trim()
        if (!message.chat().group()) return text
        if (message.chat().id() == config.fileStorageChatId || message.isAutomaticForward() == true) return null
        if (text.startsWith("https://") || text.startsWith("http://")) return text
        val command = text.substringBefore('@')
        if (command !in commands) return null
        if (text != command) {
            val target = text.substringAfter('@')
            if (username == null) telegram { username = api.executeIo(GetMe()).user().username() }
            if (!target.equals(username, ignoreCase = true)) return null
        }
        return command
    }

    fun membership(event: ChatMemberUpdated) {
        if (!config.transcription || !event.chat().group() || event.chat().id() == config.fileStorageChatId) return
        val chat = event.chat().id()
        val member = event.newChatMember()
        val joined = !event.oldChatMember().present() && member.present()
        val admin = member.status() == ChatMember.Status.administrator
        val state = store.membership(chat, admin, joined, event.date().toLong()) ?: return
        if (state.enabled && (joined || admin)) telegram { panel(chat, state, event.from().locale()) }
    }

    fun incoming(message: Message) {
        if (!config.transcription || !message.chat().group() || message.chat().id() == config.fileStorageChatId) return
        val chat = message.chat().id()
        val old = message.migrateFromChatId()
        val new = message.migrateToChatId()
        if (old != null || new != null) {
            store.migrate(old ?: chat, new ?: chat)
            telegram { refresh(new ?: chat) }
            return
        }
        val recording = message.recording() ?: return
        store.enqueue(recording, message.date().toLong())
    }

    private suspend fun refresh(chat: Long): GroupSettings? {
        val admin = api.executeIo(GetChatMember(chat, botId)).chatMember().status() == ChatMember.Status.administrator
        return store.membership(chat, admin, false, Instant.now().epochSecond) ?: store.settings(chat)
    }

    fun show(chat: Long, language: BotLanguage) = telegram {
        val state = if (config.transcription) refresh(chat) else null
        if (state != null) {
            panel(chat, state, language)
        } else {
            api.executeIo(SendMessage(chat, messages.text(language, MessageKey.GROUP_UNAVAILABLE)))
        }
    }

    fun callback(query: CallbackQuery) = telegram {
        val user = query.from()
        val language = user.locale()
        val message = query.maybeInaccessibleMessage() as? Message
        val action = Regex("gt:(on|off):([0-9]+)").matchEntire(query.data())
        val revision = action?.groupValues?.get(2)?.toLongOrNull()
        val denied = AnswerCallbackQuery(query.id()).text(messages.text(language, MessageKey.GROUP_DENIED))
        if (!config.transcription || message == null || !message.chat().group() || message.from()?.id() != botId ||
            message.chat().id() == config.fileStorageChatId ||
            message.forwardOrigin() != null || revision == null
        ) {
            api.executeIo(denied)
            return@telegram
        }
        val chat = message.chat().id()
        val admins = api.executeIo(GetChatAdministrators(chat)).administrators()
        if (admins.none { it.user().id() == user.id() && it.status() in setOf(ChatMember.Status.creator, ChatMember.Status.administrator) }) {
            api.executeIo(denied)
            return@telegram
        }
        val changed = store.change(chat, revision, action.groupValues[1] == "on")
        val ack = AnswerCallbackQuery(query.id())
        if (!changed) ack.text(messages.text(language, MessageKey.GROUP_STALE))
        api.executeIo(ack)
        store.settings(chat)?.let { panel(chat, it, language, message.messageId()) }
    }

    private suspend fun panel(chat: Long, state: GroupSettings, language: BotLanguage, message: Int? = null) {
        val key = when {
            !state.enabled -> MessageKey.GROUP_OFF
            !state.admin -> MessageKey.GROUP_WAITING
            else -> MessageKey.GROUP_ON
        }
        val text = messages.text(language, key)
        val label = if (state.enabled) MessageKey.GROUP_DISABLE else MessageKey.GROUP_ENABLE
        val action = if (state.enabled) "off" else "on"
        val keyboard = InlineKeyboardMarkup(
            InlineKeyboardButton(messages.text(language, label)).callbackData("gt:$action:${state.revision}"),
        )
        if (message == null) {
            api.executeIo(SendMessage(chat, text).disableNotification(true).replyMarkup(keyboard))
        } else {
            api.executeIo(EditMessageText(chat, message, text).replyMarkup(keyboard))
        }
    }

    private fun telegram(action: suspend () -> Unit) {
        try {
            runBlocking { withTimeout(4000) { action() } }
        } catch (e: Exception) {
            log.warn("Group settings request failed: {}", e.javaClass.simpleName)
        }
    }
}
