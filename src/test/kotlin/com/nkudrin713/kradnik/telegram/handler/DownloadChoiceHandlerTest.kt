package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.download.choice.CANCEL_OPTION_KEY
import com.nkudrin713.kradnik.download.choice.DownloadChoiceCancellation
import com.nkudrin713.kradnik.download.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSelection
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSession
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSessionService
import com.nkudrin713.kradnik.download.choice.REPEAT_LAST_OPTION_KEY
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformDisabledException
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.telegram.DownloadChoiceCallback
import com.nkudrin713.kradnik.telegram.DownloadChoiceCoordinator
import com.nkudrin713.kradnik.telegram.PrepareDownloadChoiceCommand
import com.nkudrin713.kradnik.telegram.TelegramDownloadStarter
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Chat
import com.pengrad.telegrambot.model.User
import com.pengrad.telegrambot.model.message.MaybeInaccessibleMessage
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import java.time.Instant
import java.util.UUID
import kotlin.test.Test

class DownloadChoiceHandlerTest {
    private val sessionService: DownloadChoiceSessionService = mockk()
    private val starter: TelegramDownloadStarter = mockk()
    private val telegramSender: TelegramSender = mockk()
    private val preferenceService: TelegramUserPreferenceService = mockk()
    private val coordinator = mockk<DownloadChoiceCoordinator>(relaxed = true)
    private val handler = DownloadChoiceHandler(
        sessionService = sessionService,
        choiceCoordinator = coordinator,
        telegramDownloadStarter = starter,
        telegramSender = telegramSender,
        preferenceService = preferenceService,
        messages = telegramMessages(),
    )
    private val token = UUID.randomUUID()

    @Test
    fun disabledPlatformShowsAlertReleasesSelectionAndKeepsMenu() {
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns readySelection()
        every { starter.start(any(), any(), any(), any(), any(), any(), any()) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)
        every { sessionService.release(token) } just runs
        every { telegramSender.answerCallback("callback-id", telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_PLATFORM_DISABLED, "YouTube"), true) } just runs

        handler.handle(callbackQuery(userId = 300), 1000)

        verify { sessionService.release(token) }
        verify(exactly = 0) { telegramSender.deleteMessage(any(), any()) }
    }

    @Test
    fun repeatsOriginalLinkUsingFreshUpdateIdentityWithoutStartingOldSelection() {
        val selection = readySelection()
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns DownloadChoiceSelection.Retry(selection.session, "https://youtu.be/last")
        every { telegramSender.answerCallback("callback-id", null, false) } just runs

        handler.handle(callbackQuery(userId = 300, callbackData = DownloadChoiceCallback.encode(token, REPEAT_LAST_OPTION_KEY)), 1000)

        verify {
            coordinator.prepareAgain(
                PrepareDownloadChoiceCommand(300, 100, 1000, 200, "https://youtu.be/last", BotLanguage.RU),
                MessageAddress.Chat(100, 500),
            )
        }
        verify(exactly = 0) { starter.start(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun ignoresUnrelatedCallbacks() {
        handler.handle(callbackQuery(userId = 300, callbackData = "mode:video"), 1000)

        verify(exactly = 0) { sessionService.select(any()) }
    }

    @Test
    fun startsSelectedDownloadAndDeletesMenu() {
        val selection = readySelection()
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns selection
        every { starter.start(any(), any(), any(), any(), any(), any(), any()) } just runs
        every { telegramSender.answerCallback("callback-id", "✅ Выбрано: 720p", false) } just runs
        every { telegramSender.deleteMessage(100, 500) } just runs

        handler.handle(callbackQuery(userId = 300), 1000)

        verify {
            starter.start(
                telegramUserId = 300,
                telegramChatId = 100,
                telegramUpdateId = 400,
                telegramRequestMessageId = 200,
                messageAddress = MessageAddress.Chat(100, 500),
                spec = selection.option.spec,
                language = BotLanguage.RU,
            )
            telegramSender.deleteMessage(100, 500)
        }
    }

    @Test
    fun cancelsAndDeletesDirectMenu() {
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.cancel(any()) } returns DownloadChoiceCancellation.Cancelled(BotLanguage.RU)
        every { telegramSender.answerCallback("callback-id", null, false) } just runs
        every { telegramSender.deleteMessage(100, 500) } just runs

        handler.handle(
            callbackQuery(
                userId = 300,
                callbackData = DownloadChoiceCallback.encode(token, CANCEL_OPTION_KEY),
            ),
            1000,
        )

        verify { telegramSender.deleteMessage(100, 500) }
        verify(exactly = 0) { sessionService.select(any()) }
        verify(exactly = 0) { starter.start(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun rejectsChoiceFromAnotherUser() {
        every { preferenceService.resolveLanguage(301) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns DownloadChoiceSelection.NotOwner
        every { telegramSender.answerCallback("callback-id", "🔒 Это меню другого пользователя", true) } just runs

        handler.handle(callbackQuery(userId = 301), 1000)

        verify(exactly = 0) { starter.start(any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { telegramSender.deleteMessage(any(), any()) }
    }

    @Test
    fun startsInlineDownloadWithoutDeletingGuestMessage() {
        val selection = readySelection().apply {
            session.telegramMenuMessageId = null
            session.telegramInlineMessageId = "inline-message"
        }
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns selection
        every { starter.start(any(), any(), any(), any(), any(), any(), any()) } just runs
        every { telegramSender.answerCallback("callback-id", "✅ Выбрано: 720p", false) } just runs

        handler.handle(callbackQuery(userId = 300, inlineMessageId = "inline-message"), 1000)

        verify {
            starter.start(
                telegramUserId = 300,
                telegramChatId = 100,
                telegramUpdateId = 400,
                telegramRequestMessageId = 200,
                messageAddress = MessageAddress.Inline("inline-message"),
                spec = selection.option.spec,
                language = BotLanguage.RU,
            )
        }
        verify(exactly = 0) { telegramSender.deleteMessage(any(), any()) }
    }

    @Test
    fun rejectsImageGroupInInlineModeAndReleasesSelection() {
        val base = readySelection()
        val selection = base.copy(
            option = base.option.copy(
                key = "images",
                label = "Все изображения",
                spec = (base.option.spec as SinglePlan).copy(outputType = OutputType.IMAGES),
            ),
        ).apply {
            session.telegramMenuMessageId = null
            session.telegramInlineMessageId = "inline-message"
        }
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns selection
        every { sessionService.release(token) } just runs
        every {
            telegramSender.answerCallback(
                "callback-id",
                telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_IMAGES_DIRECT_CHAT_ONLY),
                true,
            )
        } just runs

        handler.handle(
            callbackQuery(
                userId = 300,
                callbackData = DownloadChoiceCallback.encode(token, "images"),
                inlineMessageId = "inline-message",
            ),
            1000,
        )

        verify { sessionService.release(token) }
        verify(exactly = 0) { starter.start(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun rejectsPostWithoutTextInInlineModeAndReleasesSelection() {
        val base = readySelection()
        val selection = base.copy(
            option = base.option.copy(
                key = "post",
                label = "Пост целиком",
                spec = (base.option.spec as SinglePlan).copy(outputType = OutputType.POST, postText = null),
            ),
        ).apply {
            session.telegramMenuMessageId = null
            session.telegramInlineMessageId = "inline-message"
        }
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns selection
        every { sessionService.release(token) } just runs
        every {
            telegramSender.answerCallback(
                "callback-id",
                telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_POST_DIRECT_CHAT_ONLY),
                true,
            )
        } just runs

        handler.handle(
            callbackQuery(
                userId = 300,
                callbackData = DownloadChoiceCallback.encode(token, "post"),
                inlineMessageId = "inline-message",
            ),
            1000,
        )

        verify { sessionService.release(token) }
        verify(exactly = 0) { starter.start(any(), any(), any(), any(), any(), any(), any()) }
    }

    private fun readySelection(): DownloadChoiceSelection.Ready {
        val option = DownloadChoiceOptionSnapshot(
            key = "video_720",
            label = "720p",
            sizeBytes = 100_000_000,
            approximateSize = false,
            available = true,
            unavailableReason = null,
            spec = SinglePlan(
                source = SourceRequest(
                    originalUrl = URL,
                    normalizedUrl = URL,
                    platform = DownloadPlatform.YOUTUBE,
                    formatSelector = "22",
                    presetName = "video_720",
                ),
                cacheKey = "cache:720",
                outputType = OutputType.VIDEO,
            ),
        )
        return DownloadChoiceSelection.Ready(
            session = DownloadChoiceSession(
                token = token,
                telegramUserId = 300,
                telegramChatId = 100,
                telegramUpdateId = 400,
                telegramRequestMessageId = 200,
                telegramMenuMessageId = 500,
                language = BotLanguage.RU,
                options = listOf(option),
                cleanupAfter = Instant.now().plusSeconds(60),
            ),
            option = option,
        )
    }

    private fun callbackQuery(
        userId: Long,
        callbackData: String = DownloadChoiceCallback.encode(token, "video_720"),
        inlineMessageId: String? = null,
    ): CallbackQuery {
        val message = mockk<MaybeInaccessibleMessage> {
            every { chat() } returns mockk<Chat> { every { id() } returns 100 }
            every { messageId() } returns 500
        }
        val user = mockk<User> {
            every { id() } returns userId
            every { languageCode() } returns "ru"
        }
        return mockk {
            every { id() } returns "callback-id"
            every { data() } returns callbackData
            every { from() } returns user
            every { inlineMessageId() } returns inlineMessageId
            every { maybeInaccessibleMessage() } returns if (inlineMessageId == null) message else null
        }
    }

    private companion object {
        private const val URL = "https://example.com/video"
    }
}
