package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.service.DownloadCancellation
import com.nkudrin713.kradnik.download.service.DownloadCancellationService
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.DownloadChoiceCoordinator
import com.nkudrin713.kradnik.telegram.PrepareDownloadChoiceCommand
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlin.test.Test

class DownloadCancellationHandlerTest {
    private val cancellations = mockk<DownloadCancellationService>()
    private val coordinator = mockk<DownloadChoiceCoordinator>()
    private val sender = mockk<TelegramSender>()
    private val preferences = mockk<TelegramUserPreferenceService>()
    private val handler = DownloadCancellationHandler(
        cancellations,
        coordinator,
        sender,
        preferences,
        telegramMessages(),
    )

    @Test
    fun cancelsJobAndShowsBackButton() {
        val job = job()
        every {
            cancellations.cancel(1, 10, MessageAddress.Chat(20, 30))
        } returns DownloadCancellation.Cancelled(job)
        every { sender.answerCallback("callback", null, false) } just runs
        every { sender.editCancelledJob(MessageAddress.Chat(20, 30), 1, BotLanguage.RU) } just runs

        handler.cancel(context, 1)
        verify(exactly = 1) { sender.answerCallback("callback", null, false) }

        verify { sender.editCancelledJob(MessageAddress.Chat(20, 30), 1, BotLanguage.RU) }
    }

    @Test
    fun preparesOriginalUrlAgainFromCancelledJob() {
        val job = job(DownloadJobStatus.CANCELLED_BY_USER)
        every {
            cancellations.cancelledJob(1, 10, MessageAddress.Chat(20, 30))
        } returns job
        every { sender.answerCallback("callback", null, false) } just runs
        every { coordinator.prepareAgain(any(), MessageAddress.Chat(20, 30)) } just runs

        handler.back(context, 1)
        verify(exactly = 1) { sender.answerCallback("callback", null, false) }

        verify {
            coordinator.prepareAgain(
                PrepareDownloadChoiceCommand(
                    telegramUserId = 10,
                    telegramChatId = 20,
                    telegramUpdateId = 100,
                    telegramRequestMessageId = 40,
                    url = "https://youtu.be/video",
                    language = BotLanguage.RU,
                ),
                MessageAddress.Chat(20, 30),
            )
        }
    }

    private val context = CallbackContext("callback", 10, 100, MessageAddress.Chat(20, 30))

    private fun job(status: DownloadJobStatus = DownloadJobStatus.QUEUED) = DownloadJob(
        status = status,
        recipient = JobRecipient(10, 20, 40, language = BotLanguage.RU),
        statusAddress = MessageAddress.Chat(20, 30),
        id = 1,
        spec = testSpec().copy(source = testSpec().source.copy(ref = testSpec().source.ref.copy(originalUrl = "https://youtu.be/video"))),
    )
}
