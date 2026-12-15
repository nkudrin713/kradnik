package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.download.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSelection
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSession
import com.nkudrin713.kradnik.download.choice.DownloadChoiceSessionService
import com.nkudrin713.kradnik.download.choice.SelectDownloadChoiceCommand
import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformAvailability
import com.nkudrin713.kradnik.download.platform.PlatformDisabledException
import com.nkudrin713.kradnik.download.service.DownloadJobService
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.localization.BotLanguage
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TelegramDownloadStarterTest {
    private val jobs = mockk<JobStore>()
    private val downloadJobService: DownloadJobService = mockk()
    private val telegramSender: TelegramSender = mockk()
    private val availability = mockk<PlatformAvailability>(relaxed = true)
    private val sessions = mockk<DownloadChoiceSessionService>()
    private val starter = TelegramDownloadStarter(
        sessions = sessions,
        downloadJobService = downloadJobService,
        jobs = jobs,
        telegramSender = telegramSender,
        availability = availability,
    )

    init {
        every { jobs.queuePosition(any()) } returns 1
        every { telegramSender.editQueuedJob(any(), any(), any(), any(), any(), any()) } just runs
    }

    @Test
    fun disabledPlatformRejectsOldChoiceWithoutStatusOrJob() {
        every { availability.requireEnabled(DownloadPlatform.YOUTUBE) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)

        assertFailsWith<PlatformDisabledException> { start(OutputType.VIDEO) }

        verify(exactly = 0) { telegramSender.sendStatus(any(), any(), any()) }
        verify(exactly = 0) { sessions.enqueue(any(), any()) }
    }

    @Test
    fun disabledPlatformRejectsPlaylistRetryWithoutStatusOrJob() {
        every { availability.requireEnabled(DownloadPlatform.YOUTUBE) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)

        assertFailsWith<PlatformDisabledException> { starter.retryPlaylist(DownloadJob(id = 1, recipient = JobRecipient(0, 0), spec = testSpec()), 300, 400, PlaylistDeliveryMode.ZIP) }

        verify(exactly = 0) { telegramSender.sendStatus(any(), any(), any()) }
        verify(exactly = 0) { downloadJobService.createRetryJob(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun createsJobWithTheProvisionalStatus() {
        val address = MessageAddress.Chat(100, 501)
        every { telegramSender.sendStatus(100, TelegramDownloadStatus.QUEUED, BotLanguage.EN) } returns 501
        every { sessions.enqueue(any(), address) } returns createdJob(address)
        start(OutputType.VIDEO)
        verify(exactly = 1) { sessions.enqueue(match { it.option.spec == spec(OutputType.VIDEO) }, address) }
        verify { telegramSender.editQueuedJob(address, 1, BotLanguage.EN, testSpec().workloadType, 1, any()) }
    }

    @Test
    fun removesDuplicateStatus() {
        every {
            telegramSender.sendStatus(100, TelegramDownloadStatus.QUEUED, BotLanguage.EN)
        } returns 500
        every {
            sessions.enqueue(any(), any())
        } returns null
        every { telegramSender.deleteMessage(100, 500) } just runs

        start(OutputType.AUDIO)

        verify { telegramSender.deleteMessage(100, 500) }
    }

    @Test
    fun removesStatusWhenJobCreationFails() {
        every {
            telegramSender.sendStatus(100, TelegramDownloadStatus.QUEUED, BotLanguage.EN)
        } returns 500
        every {
            sessions.enqueue(any(), any())
        } throws IllegalStateException("database error")
        every { telegramSender.deleteMessage(100, 500) } just runs

        assertFailsWith<IllegalStateException> {
            start(OutputType.VIDEO)
        }

        verify { telegramSender.deleteMessage(100, 500) }
    }

    @Test
    fun reusesInlineMessageAsJobStatus() {
        val address = MessageAddress.Inline("inline-message")
        every { sessions.enqueue(any(), address) } returns createdJob(address)
        start(OutputType.VIDEO, address)
        verify { telegramSender.editQueuedJob(address, 1, BotLanguage.EN, testSpec().workloadType, 1, any()) }
        verify(exactly = 0) { telegramSender.sendStatus(any(), any(), any()) }
    }

    @Test
    fun lostInlineRaceDoesNotReplaceTheMenu() {
        val address = MessageAddress.Inline("inline-message")
        every { sessions.enqueue(any(), address) } returns null
        start(OutputType.VIDEO, address)
        verify(exactly = 0) { telegramSender.editQueuedJob(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun queuesRetryWithNewStatusMessage() {
        val source = DownloadJob(recipient = JobRecipient(300, 100, language = BotLanguage.RU), id = 1, spec = testSpec())
        val retry = DownloadJob(
            recipient = JobRecipient(300, 100, language = BotLanguage.RU),
            statusAddress = MessageAddress.Chat(100, 500),
            id = 2,
            spec = testSpec(),
        )
        every { telegramSender.sendStatus(100, TelegramDownloadStatus.QUEUED, BotLanguage.RU) } returns 500
        every { downloadJobService.createRetryJob(1, 300, 100, 400, 500, PlaylistDeliveryMode.ZIP) } returns retry

        assertEquals(retry, starter.retryPlaylist(source, 300, 400, PlaylistDeliveryMode.ZIP))

        verify { telegramSender.editQueuedJob(MessageAddress.Chat(100, 500), 2, BotLanguage.RU, retry.spec.workloadType, 1, any()) }
    }

    private fun start(
        outputType: OutputType,
        messageAddress: MessageAddress = MessageAddress.Chat(100, 500),
    ) {
        val session = DownloadChoiceSession(telegramUserId = 300, telegramChatId = 100, telegramUpdateId = 400, telegramRequestMessageId = 200)
        val option = DownloadChoiceOptionSnapshot("video", "Video", null, false, true, null, spec(outputType))
        val command = SelectDownloadChoiceCommand(session.token, option.key, 300, 100, 500)
        starter.start(DownloadChoiceSelection.Ready(command, session, option), messageAddress)
    }

    private fun spec(outputType: OutputType): SinglePlan {
        return SinglePlan(
            source = SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, URL, URL), "preset", ExtractorSettings("format")),
            cacheKey = "video",
            outputType = outputType,
        )
    }

    private fun createdJob(address: MessageAddress) = DownloadJob(
        id = 1,
        recipient = JobRecipient(300, 100, 200),
        statusAddress = address,
        spec = spec(OutputType.VIDEO),
    )

    private companion object {
        private const val URL = "https://example.com/video"
    }
}
