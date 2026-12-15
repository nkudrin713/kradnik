package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.DownloadChoiceCallback
import com.nkudrin713.kradnik.telegram.DownloadChoiceCoordinator
import com.nkudrin713.kradnik.telegram.PrepareDownloadChoiceCommand
import com.nkudrin713.kradnik.telegram.TelegramDonationSender
import com.nkudrin713.kradnik.telegram.TelegramLanguageSelector
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.UserActivity
import com.nkudrin713.kradnik.telegram.localization.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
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
    private val coordinator: DownloadChoiceCoordinator = mockk()
    private val choiceHandler: DownloadChoiceHandler = mockk()
    private val cancellationHandler: DownloadCancellationHandler = mockk(relaxed = true)
    private val retryHandler: PlaylistRetryHandler = mockk(relaxed = true)
    private val telegramSender: TelegramSender = mockk()
    private val donationSender: TelegramDonationSender = mockk()
    private val languageSelector: TelegramLanguageSelector = mockk()
    private val preferenceService: TelegramUserPreferenceService = mockk()
    private val userActivity: UserActivity = mockk(relaxed = true)

    @Test
    fun deletesPinServiceMessage() {
        val update = updateWithPinnedMessage(chatId = 100, messageId = 200)
        every { telegramSender.deleteMessage(100, 200) } just runs

        handler().handle(update)

        verify { telegramSender.deleteMessage(100, 200) }
        verify(exactly = 0) { coordinator.prepare(any()) }
        verify(exactly = 0) { choiceHandler.handle(any(), any()) }
    }

    @Test
    fun continuesWhenPinServiceMessageCannotBeDeleted() {
        val update = updateWithPinnedMessage(chatId = 100, messageId = 200)
        every { telegramSender.deleteMessage(100, 200) } throws IllegalStateException("deletion failed")

        handler().handle(update)

        verify(exactly = 1) { telegramSender.deleteMessage(100, 200) }
        verify(exactly = 0) { coordinator.prepare(any()) }
        verify(exactly = 0) { choiceHandler.handle(any(), any()) }
    }

    @Test
    fun handlesSimpleCommandsDirectly() {
        every { telegramSender.sendMessage(100, any()) } just runs
        every { preferenceService.selectedLanguage(300) } returns BotLanguage.RU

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
        every { preferenceService.selectedLanguage(300) } returns null
        every { languageSelector.show(100) } just runs

        handler().handle(textUpdate("/start", languageCode = null))

        verify { languageSelector.show(100) }
        verify(exactly = 0) { telegramSender.sendMessage(any(), any()) }
    }

    @Test
    fun defaultsToEnglishWhenLanguageWasNotSelected() {
        every { preferenceService.selectedLanguage(300) } returns null
        every { telegramSender.sendMessage(100, "🔗 I need a link") } just runs

        handler().handle(textUpdate("unknown", languageCode = "ru"))

        verify { telegramSender.sendMessage(100, "🔗 I need a link") }
    }

    @Test
    fun sendsDonationLinkWhenConfigured() {
        every {
            donationSender.sendMessage(100, "https://example.com/donate", BotLanguage.RU)
        } just runs
        every { preferenceService.selectedLanguage(300) } returns BotLanguage.RU

        handler(donationUrl = "https://example.com/donate").handle(textUpdate("/donate"))

        verify { donationSender.sendMessage(100, "https://example.com/donate", BotLanguage.RU) }
    }

    @Test
    fun sendsDonationFallbackWhenLinkIsMissing() {
        every { telegramSender.sendMessage(100, any()) } just runs
        every { preferenceService.selectedLanguage(300) } returns BotLanguage.RU

        handler().handle(textUpdate("/donate"))

        verify { telegramSender.sendMessage(100, "Донат еще не настроен. Пиратская бухгалтерия спит.") }
    }

    @Test
    fun preparesDownloadChoiceForUrl() {
        every { coordinator.prepare(any()) } just runs
        every { preferenceService.selectedLanguage(300) } returns BotLanguage.RU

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

    private fun handler(donationUrl: String = ""): TelegramUpdateHandler {
        return TelegramUpdateHandler(
            downloadChoiceCoordinator = coordinator,
            downloadChoiceHandler = choiceHandler,
            downloadCancellationHandler = cancellationHandler,
            playlistRetryHandler = retryHandler,
            telegramSender = telegramSender,
            telegramDonationSender = donationSender,
            languageSelector = languageSelector,
            preferenceService = preferenceService,
            userActivity = userActivity,
            messages = telegramMessages(),
            donationUrl = donationUrl,
        )
    }

    private fun updateWithPinnedMessage(chatId: Long, messageId: Int): Update {
        val message = mockk<Message> {
            every { pinnedMessage() } returns mockk()
            every { chat() } returns mockk<Chat> { every { id() } returns chatId }
            every { messageId() } returns messageId
        }
        return mockk {
            every { guestMessage() } returns null
            every { message() } returns message
        }
    }

    private fun textUpdate(text: String, languageCode: String? = "ru"): Update {
        val message = mockk<Message> {
            every { pinnedMessage() } returns null
            every { text() } returns text
            every { chat() } returns mockk<Chat> { every { id() } returns 100 }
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
