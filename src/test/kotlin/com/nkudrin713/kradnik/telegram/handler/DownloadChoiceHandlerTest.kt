package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.CANCEL_OPTION_KEY
import com.nkudrin713.kradnik.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.choice.DownloadChoiceSelection
import com.nkudrin713.kradnik.choice.DownloadChoiceService
import com.nkudrin713.kradnik.choice.DownloadChoiceSession
import com.nkudrin713.kradnik.choice.REPEAT_LAST_OPTION_KEY
import com.nkudrin713.kradnik.choice.SelectDownloadChoiceCommand
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.PlatformDisabledException
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.nkudrin713.kradnik.telegram.view.DownloadChoiceCallback
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFailsWith

class DownloadChoiceHandlerTest {
    private val sessionService: DownloadChoiceService = mockk()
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
    fun disabledPlatformShowsAlertAndKeepsMenu() {
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns readySelection()
        every { starter.start(any(), any()) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)
        every { telegramSender.answerCallback("callback-id", telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_PLATFORM_DISABLED, "YouTube"), true) } just runs

        choose(userId = 300)

        verify(exactly = 0) { sessionService.releaseRetry(any()) }
        verify(exactly = 0) { telegramSender.deleteMessage(any(), any()) }
    }

    @Test
    fun repeatsOriginalLinkUsingFreshUpdateIdentityWithoutStartingOldSelection() {
        val selection = readySelection()
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns DownloadChoiceSelection.Retry(selection.session, "https://youtu.be/last")
        every { telegramSender.answerCallback("callback-id", null, false) } just runs

        choose(userId = 300, key = REPEAT_LAST_OPTION_KEY)

        verify {
            coordinator.prepareAgain(
                PrepareDownloadChoiceCommand(300, 100, 1000, 200, "https://youtu.be/last", BotLanguage.RU),
                MessageAddress.Chat(100, 500),
            )
        }
        verify(exactly = 0) { starter.start(any(), any()) }
    }

    @Test
    fun failedRetryPreparationReleasesJustThatAttemptAndAnswersOnce() {
        val retry = DownloadChoiceSelection.Retry(readySelection().session, URL)
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns retry
        every { sessionService.releaseRetry(retry) } just runs
        every { telegramSender.answerCallback("callback-id", null, false) } just runs
        every { coordinator.prepareAgain(any(), any()) } throws IllegalStateException("queue closed")

        assertFailsWith<IllegalStateException> { choose(300, REPEAT_LAST_OPTION_KEY) }

        verify(exactly = 1) { sessionService.releaseRetry(retry) }
        verify(exactly = 1) { telegramSender.answerCallback("callback-id", null, false) }
    }

    @Test
    fun lostRaceDoesNotReportSuccessOrDeleteTheMenu() {
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns readySelection()
        every { starter.start(any(), any()) } returns null
        every { telegramSender.answerCallback("callback-id", telegramMessages().text(BotLanguage.RU, MessageKey.CHOICE_MENU_INVALID), true) } just runs
        choose(300)
        verify(exactly = 0) { telegramSender.deleteMessage(any(), any()) }
        verify(exactly = 0) { sessionService.releaseRetry(any()) }
    }

    @Test
    fun startsSelectedDownloadAndDeletesMenu() {
        val selection = readySelection()
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns selection
        every { starter.start(any(), any()) } returns mockk()
        every { telegramSender.answerCallback("callback-id", "✅ Выбрано: 720p", false) } just runs
        every { telegramSender.deleteMessage(100, 500) } just runs

        choose(userId = 300)

        verify {
            starter.start(selection, MessageAddress.Chat(100, 500))
            telegramSender.deleteMessage(100, 500)
        }
    }

    @Test
    fun cancelsAndDeletesDirectMenu() {
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns DownloadChoiceSelection.Cancelled(BotLanguage.RU)
        every { telegramSender.answerCallback("callback-id", null, false) } just runs
        every { telegramSender.deleteMessage(100, 500) } just runs

        choose(300, CANCEL_OPTION_KEY)

        verify { telegramSender.deleteMessage(100, 500) }
        verify { sessionService.select(SelectDownloadChoiceCommand(token, CANCEL_OPTION_KEY, 300, MessageAddress.Chat(100, 500), 1000)) }
        verify(exactly = 0) { starter.start(any(), any()) }
    }

    @Test
    fun rejectsChoiceFromAnotherUser() {
        every { preferenceService.resolveLanguage(301) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns DownloadChoiceSelection.NotOwner
        every { telegramSender.answerCallback("callback-id", "🔒 Это меню другого пользователя", true) } just runs

        choose(userId = 301)

        verify(exactly = 0) { starter.start(any(), any()) }
        verify(exactly = 0) { telegramSender.deleteMessage(any(), any()) }
    }

    @Test
    fun startsInlineDownloadWithoutDeletingGuestMessage() {
        val ready = readySelection()
        val selection = ready.copy(session = ready.session.copy(telegramMenuMessageId = null, telegramInlineMessageId = "inline-message"))
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        every { sessionService.select(any()) } returns selection
        every { starter.start(any(), any()) } returns mockk()
        every { telegramSender.answerCallback("callback-id", "✅ Выбрано: 720p", false) } just runs

        choose(userId = 300, inlineMessageId = "inline-message")

        verify {
            starter.start(selection, MessageAddress.Inline("inline-message"))
        }
        verify(exactly = 0) { telegramSender.deleteMessage(any(), any()) }
    }

    @Test
    fun showsInlineRejectionWithoutStartingOrReleasingTheMenu() {
        every { preferenceService.resolveLanguage(300) } returns BotLanguage.RU
        val reason = telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_POST_DIRECT_CHAT_ONLY)
        every { sessionService.select(any()) } returns DownloadChoiceSelection.Unavailable(reason)
        every { telegramSender.answerCallback("callback-id", reason, true) } just runs

        choose(300, "post", "inline-message")

        verify(exactly = 0) { sessionService.releaseRetry(any()) }
        verify(exactly = 0) { starter.start(any(), any()) }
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
                source = SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, URL, URL), "video_720", ExtractorSettings("22")),
                cacheKey = "cache:720",
                outputType = OutputType.VIDEO,
            ),
        )
        return DownloadChoiceSelection.Ready(
            command = SelectDownloadChoiceCommand(token, option.key, 300, MessageAddress.Chat(100, 500), 1000),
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

    private fun choose(userId: Long, key: String = "video_720", inlineMessageId: String? = null) {
        val address = inlineMessageId?.let(MessageAddress::Inline) ?: MessageAddress.Chat(100, 500)
        handler.handle(CallbackContext("callback-id", userId, 1000, address), DownloadChoiceCallback(token, key))
        verify(exactly = 1) { telegramSender.answerCallback("callback-id", any(), any()) }
    }

    private companion object {
        private const val URL = "https://example.com/video"
    }
}
