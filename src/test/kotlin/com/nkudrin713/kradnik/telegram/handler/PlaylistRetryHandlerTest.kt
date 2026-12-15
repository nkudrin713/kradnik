package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformDisabledException
import com.nkudrin713.kradnik.download.service.DownloadJobService
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.TelegramDownloadStarter
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.TelegramUserPreferenceService
import com.nkudrin713.kradnik.telegram.localization.telegramMessages
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlin.test.Test

class PlaylistRetryHandlerTest {
    private val jobs = mockk<DownloadJobService>()
    private val starter = mockk<TelegramDownloadStarter>()
    private val sender = mockk<TelegramSender>()
    private val preferences = mockk<TelegramUserPreferenceService>()
    private val handler = PlaylistRetryHandler(jobs, starter, sender, preferences, telegramMessages())

    @Test
    fun disabledPlatformShowsLocalizedAlert() {
        val source = source()
        every { preferences.resolveLanguage(10) } returns BotLanguage.RU
        every { jobs.retrySource(1, 10, 20) } returns source
        every { starter.retryPlaylist(source, 10, 100, PlaylistDeliveryMode.ZIP) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)
        every { sender.answerCallback("callback", telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_PLATFORM_DISABLED, "YouTube"), true) } just runs

        handler.handle(context, 1, PlaylistDeliveryMode.ZIP)
        verify(exactly = 1) { sender.answerCallback("callback", any(), any()) }
    }

    @Test
    fun startsZipRetryForOwner() {
        val source = source()
        every { preferences.resolveLanguage(10) } returns BotLanguage.RU
        every { jobs.retrySource(1, 10, 20) } returns source
        every { starter.retryPlaylist(source, 10, 100, PlaylistDeliveryMode.ZIP) } returns source
        every { sender.answerCallback("callback", null, false) } just runs

        handler.handle(context, 1, PlaylistDeliveryMode.ZIP)
        verify(exactly = 1) { sender.answerCallback("callback", any(), any()) }

        verify { starter.retryPlaylist(source, 10, 100, PlaylistDeliveryMode.ZIP) }
    }

    @Test
    fun rejectsRetryForWrongUser() {
        every { preferences.resolveLanguage(10) } returns BotLanguage.RU
        every { jobs.retrySource(1, 10, 20) } returns null
        every { sender.answerCallback("callback", telegramMessages().text(BotLanguage.RU, MessageKey.RETRY_UNAVAILABLE), true) } just runs

        handler.handle(context, 1, PlaylistDeliveryMode.AUDIO_MESSAGES)
        verify(exactly = 1) { sender.answerCallback("callback", any(), any()) }

        verify(exactly = 0) { starter.retryPlaylist(any(), any(), any(), any()) }
    }

    private val context = CallbackContext("callback", 10, 100, MessageAddress.Chat(20, 30))

    private fun source() = DownloadJob(
        recipient = JobRecipient(10, 20),
        id = 1,
        spec = PlaylistPlan(
            source = testSpec().source,
            deliveryMode = PlaylistDeliveryMode.ZIP,
            entries = emptyList(),
            cacheKey = testSpec().cacheKey,
        ),
    )
}
