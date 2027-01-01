package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreference
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.UserActivity
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.nkudrin713.kradnik.telegram.view.DownloadChoiceCallback
import com.nkudrin713.kradnik.transcription.GroupTranscriptionHandler
import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Chat
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.Update
import com.pengrad.telegrambot.model.User
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import java.util.UUID
import kotlin.test.Test

class TelegramUpdateHandlerTest {
    private val jobs = mockk<JobStore>()
    private val settings = mockk<TelegramSettingsHandler>(relaxed = true)
    private val coordinator: DownloadChoiceCoordinator = mockk()
    private val choiceHandler: DownloadChoiceHandler = mockk()
    private val cancellationHandler: DownloadCancellationHandler = mockk(relaxed = true)
    private val retryHandler: PlaylistRetryHandler = mockk(relaxed = true)
    private val telegramSender: TelegramSender = mockk()
    private val languageSelector: TelegramLanguageSelector = mockk()
    private val preferenceService: TelegramUserPreferenceService = mockk()
    private val userActivity: UserActivity = mockk(relaxed = true)

    @Test
    fun handlesSimpleCommandsDirectly() {
        every { telegramSender.sendMessage(100, any()) } just runs
        every { preferenceService.preferences(300) } returns TelegramUserPreference(300, BotLanguage.RU)

        handler().handle(textUpdate("/start"))
        handler().handle(textUpdate("/help"))
        handler().handle(textUpdate("/legal"))
        handler().handle(textUpdate("unknown"))

        verify { telegramSender.sendMessage(100, "🔗 Пришли ссылку на медиа") }
        verify { telegramSender.sendMessage(100, telegramMessages().text(BotLanguage.RU, MessageKey.HELP)) }
        verify { telegramSender.sendMessage(100, match { it.startsWith("Дисклеймер:") }) }
        verify { telegramSender.sendMessage(100, "🔗 Нужна ссылка") }
        verify(exactly = 4) { userActivity.record(300) }
    }

    @Test
    fun asksForLanguageOnFirstStart() {
        every { preferenceService.preferences(300) } returns null
        every { languageSelector.show(100) } just runs

        handler().handle(textUpdate("/start", languageCode = null))

        verify { languageSelector.show(100) }
        verify(exactly = 0) { telegramSender.sendMessage(any(), any()) }
    }

    @Test
    fun defaultsToEnglishWhenLanguageWasNotSelected() {
        every { preferenceService.preferences(300) } returns null
        every { telegramSender.sendMessage(100, "🔗 I need a link") } just runs

        handler().handle(textUpdate("unknown", languageCode = "ru"))

        verify { telegramSender.sendMessage(100, "🔗 I need a link") }
    }

    @Test
    fun sendsLocalizedDonationMessageWithPaymentLink() {
        every { preferenceService.preferences(300) } returns TelegramUserPreference(300, BotLanguage.RU)
        every { telegramSender.sendMessage(100, any(), any()) } just runs

        handler().handle(textUpdate("/donate"))

        val messages = telegramMessages()
        verify {
            telegramSender.sendMessage(
                100,
                messages.text(BotLanguage.RU, MessageKey.DONATION_MESSAGE),
                match {
                    val button = it.inlineKeyboard().single().single()
                    button.text == messages.text(BotLanguage.RU, MessageKey.DONATION_BUTTON) &&
                        button.url == "https://pay.cloudtips.ru/p/6f779a3d"
                },
            )
        }
    }

    @Test
    fun personalPreferencesAreOnlyAppliedInPrivateChats() {
        val prefs = TelegramUserPreference(300, BotLanguage.RU, DownloadMode.AUDIO, true)
        every { preferenceService.preferences(300) } returns prefs
        every { coordinator.prepare(any()) } just runs
        handler().handle(textUpdate("/settings", chatId = 300))
        handler().handle(textUpdate("https://example.com/video", chatId = 300))
        handler().handle(textUpdate("https://example.com/video", chatId = -100))
        verify { settings.show(300, prefs) }
        verify { coordinator.prepare(match { it.telegramChatId == 300L && it.mode == DownloadMode.AUDIO && it.subtitles }) }
        verify { coordinator.prepare(match { it.telegramChatId == -100L && it.mode == DownloadMode.ASK && !it.subtitles }) }
    }

    @Test
    fun otherFormatOpensManualSelectionOnlyForTheOwner() {
        val update = callbackUpdate("job:other:123")
        val query = update.callbackQuery()
        every { query.inlineMessageId() } returns null
        every { query.maybeInaccessibleMessage() } returns mockk {
            every { chat() } returns mockk<Chat> { every { id() } returns 300 }
            every { messageId() } returns 30
        }
        every { preferenceService.preferences(300) } returns TelegramUserPreference(300, BotLanguage.RU, DownloadMode.AUDIO, true)
        every { telegramSender.answerCallback(any(), any(), any()) } just runs
        every { coordinator.prepare(any()) } just runs
        val url = "https://example.com/video"
        val plan = testSpec().copy(source = testSpec().source.copy(ref = testSpec().source.ref.copy(originalUrl = url)))
        every { jobs.findById(123) } returns DownloadJob(plan, 123, JobRecipient(99, 99, 42, automatic = true))
        handler().handle(update)
        verify(exactly = 0) { coordinator.prepare(any()) }
        every { jobs.findById(123) } returns DownloadJob(plan, 123, JobRecipient(300, 300, 42, automatic = true))
        handler().handle(update)
        verify { coordinator.prepare(PrepareDownloadChoiceCommand(300, 300, 500, 42, url, BotLanguage.RU, subtitles = true)) }
    }

    @Test
    fun preparesDownloadChoiceForUrl() {
        every { coordinator.prepare(any()) } just runs
        every { preferenceService.preferences(300) } returns TelegramUserPreference(300, BotLanguage.RU)

        handler().handle(textUpdate("https://example.com/video"))

        verify {
            coordinator.prepare(
                PrepareDownloadChoiceCommand(
                    telegramUserId = 300,
                    telegramChatId = 100,
                    telegramUpdateId = 400,
                    telegramRequestMessageId = 200,
                    url = "https://example.com/video",
                    language = BotLanguage.RU,
                ),
            )
        }
    }

    @Test
    fun routesEachCallbackOnlyToItsOwner() {
        val token = UUID.randomUUID()
        val context = CallbackContext("id", 300, 500, MessageAddress.Inline("inline"))
        every { languageSelector.handle(any(), any()) } just runs
        every { choiceHandler.handle(any(), any()) } just runs
        val handler = handler()
        for (data in listOf("lang:ru", "dl:$token:video_720", " job:cancel:7 ", "job:back:7", "job:retry_audio:7", "job:retry_zip:7")) {
            handler.handle(callbackUpdate(data))
        }
        verify(exactly = 1) { languageSelector.handle(context, BotLanguage.RU) }
        verify(exactly = 1) { choiceHandler.handle(context, DownloadChoiceCallback(token, "video_720")) }
        verify(exactly = 1) { cancellationHandler.cancel(context, 7) }
        verify(exactly = 1) { cancellationHandler.back(context, 7) }
        verify(exactly = 1) { retryHandler.handle(context, 7, PlaylistDeliveryMode.AUDIO_MESSAGES) }
        verify(exactly = 1) { retryHandler.handle(context, 7, PlaylistDeliveryMode.ZIP) }
        verify(exactly = 6) { userActivity.record(300) }
        confirmVerified(languageSelector, choiceHandler, cancellationHandler, retryHandler)
    }

    @Test
    fun ignoresUnknownMalformedAndRemovedCallbacks() {
        for (data in listOf("mode:video", "job:queue:1", "job:cancel:0", "lang:unknown", "dl:token:option")) {
            handler().handle(callbackUpdate(data))
        }
        verify(exactly = 0) {
            languageSelector.handle(any(), any())
            choiceHandler.handle(any(), any())
            retryHandler.handle(any(), any(), any())
            cancellationHandler.cancel(any(), any())
            cancellationHandler.back(any(), any())
        }
    }

    @Test
    fun routesChatAddressAndReadsCallbackDataOnce() {
        val update = callbackUpdate("job:cancel:1")
        val query = update.callbackQuery()
        every { query.inlineMessageId() } returns null
        every { query.maybeInaccessibleMessage() } returns mockk {
            every { chat() } returns mockk<Chat> { every { id() } returns 20 }
            every { messageId() } returns 30
        }
        handler().handle(update)
        verify(exactly = 1) { query.data() }
        verify(exactly = 1) { cancellationHandler.cancel(CallbackContext("id", 300, 500, MessageAddress.Chat(20, 30)), 1) }
    }

    private fun callbackUpdate(value: String): Update {
        val query = mockk<CallbackQuery> {
            every { data() } returns value
            every { id() } returns "id"
            every { inlineMessageId() } returns "inline"
            every { from() } returns mockk<User> { every { id() } returns 300 }
        }
        return mockk {
            every { updateId() } returns 500
            every { guestMessage() } returns null
            every { message() } returns null
            every { callbackQuery() } returns query
        }
    }

    @Test
    fun preparesGuestDownloadFromMentionAndUrl() {
        every { coordinator.prepare(any()) } just runs
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU

        handler().handle(guestUpdate("@kradnik_bot https://example.com/video"))

        verify {
            coordinator.prepare(
                PrepareDownloadChoiceCommand(
                    telegramUserId = 300,
                    telegramChatId = 100,
                    telegramUpdateId = 400,
                    telegramRequestMessageId = 200,
                    url = "https://example.com/video",
                    language = BotLanguage.RU,
                    guestQueryId = "guest-query",
                ),
            )
        }
    }

    @Test
    fun ignoresGuestMentionsWithoutDownloadLink() {
        handler().handle(guestUpdate("@kradnik_bot"))
        handler().handle(guestUpdate("@kradnik_bot не-ссылка"))
        handler().handle(guestUpdate("@kradnik_bot советую этого бота"))

        verify(exactly = 0) { telegramSender.answerGuestMessage(any(), any(), any()) }
        verify(exactly = 0) { telegramSender.sendMessage(any(), any()) }
        verify(exactly = 0) { preferenceService.resolveLanguage(any()) }
        verify(exactly = 0) { coordinator.prepare(any()) }
    }

    private fun handler(): TelegramUpdateHandler {
        return TelegramUpdateHandler(
            downloadChoiceCoordinator = coordinator,
            downloadChoiceHandler = choiceHandler,
            downloadCancellationHandler = cancellationHandler,
            playlistRetryHandler = retryHandler,
            telegramSender = telegramSender,
            languageSelector = languageSelector,
            preferenceService = preferenceService,
            userActivity = userActivity,
            messages = telegramMessages(),
            settings = settings,
            jobs = jobs,
            groups = mockk { every { groupText(any()) } answers { firstArg<Message>().text().trim() } },
        )
    }

    private fun textUpdate(text: String, languageCode: String? = "ru", chatId: Long = 100): Update {
        val message = mockk<Message> {
            every { text() } returns text
            every { chat() } returns mockk<Chat> { every { id() } returns chatId }
            every { messageId() } returns 200
            every { from() } returns mockk<User> {
                every { id() } returns 300
                every { languageCode() } returns languageCode
            }
        }
        return mockk {
            every { guestMessage() } returns null
            every { message() } returns message
            every { updateId() } returns 400
        }
    }

    private fun guestUpdate(text: String): Update {
        val message = mockk<Message> {
            every { text() } returns text
            every { guestQueryId() } returns "guest-query"
            every { chat() } returns mockk<Chat> { every { id() } returns 100 }
            every { messageId() } returns 200
            every { from() } returns mockk<User> {
                every { id() } returns 300
                every { languageCode() } returns "ru"
            }
        }
        return mockk {
            every { guestMessage() } returns message
            every { message() } returns null
            every { updateId() } returns 400
        }
    }
}
