package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformAvailability
import com.nkudrin713.kradnik.download.platform.PlatformDisabledException
import com.nkudrin713.kradnik.download.service.CreateDownloadJobCommand
import com.nkudrin713.kradnik.download.service.DownloadJobService
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.localization.BotLanguage
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TelegramDownloadStarterTest {
    private val downloadJobService: DownloadJobService = mockk()
    private val telegramSender: TelegramSender = mockk()
    private val availability = mockk<PlatformAvailability>(relaxed = true)
    private val starter = TelegramDownloadStarter(
        downloadJobService = downloadJobService,
        telegramSender = telegramSender,
        availability = availability,
    )

    init {
        every { downloadJobService.queuePosition(any()) } returns 1
        every { telegramSender.editQueuedJob(any(), any(), any(), any(), any(), any()) } just runs
    }

    @Test
    fun disabledPlatformRejectsOldChoiceWithoutStatusOrJob() {
        every { availability.requireEnabled(DownloadPlatform.YOUTUBE) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)

        assertFailsWith<PlatformDisabledException> { start(OutputType.VIDEO) }

        verify(exactly = 0) { telegramSender.sendStatus(any(), any(), any()) }
        verify(exactly = 0) { downloadJobService.createJob(any()) }
    }

    @Test
    fun disabledPlatformRejectsPlaylistRetryWithoutStatusOrJob() {
        every { availability.requireEnabled(DownloadPlatform.YOUTUBE) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)

        assertFailsWith<PlatformDisabledException> { starter.retryPlaylist(DownloadJob(spec = testSpec()), 300, 400, PlaylistDeliveryMode.ZIP) }

        verify(exactly = 0) { telegramSender.sendStatus(any(), any(), any()) }
        verify(exactly = 0) { downloadJobService.createRetryJob(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun createsJobWithRequestMessage() {
        val command = slot<CreateDownloadJobCommand>()
        every {
            telegramSender.sendStatus(100, TelegramDownloadStatus.QUEUED, BotLanguage.EN)
        } returns 500
        every {
            downloadJobService.createJob(capture(command))
        } answers { createdJob(command.captured) }

        start(OutputType.VIDEO)

        assertEquals(200, command.captured.telegramRequestMessageId)
        assertEquals(BotLanguage.EN, command.captured.language)
        assertEquals("video", command.captured.spec.cacheKey)
    }

    @Test
    fun removesDuplicateStatus() {
        every {
            telegramSender.sendStatus(100, TelegramDownloadStatus.QUEUED, BotLanguage.EN)
        } returns 500
        every {
            downloadJobService.createJob(any())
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
            downloadJobService.createJob(any())
        } throws IllegalStateException("database error")
        every { telegramSender.deleteMessage(100, 500) } just runs

        assertFailsWith<IllegalStateException> {
            start(OutputType.VIDEO)
        }

        verify { telegramSender.deleteMessage(100, 500) }
    }

    @Test
    fun reusesInlineMessageAsJobStatus() {
        val command = slot<CreateDownloadJobCommand>()
        val address = MessageAddress.Inline("inline-message")
        every { telegramSender.editStatus(address, TelegramDownloadStatus.QUEUED, BotLanguage.EN) } just runs
        every { downloadJobService.createJob(capture(command)) } answers { createdJob(command.captured) }

        start(OutputType.VIDEO, address)

        assertEquals("inline-message", command.captured.telegramInlineMessageId)
        assertEquals(null, command.captured.telegramStatusMessageId)
        verify(exactly = 0) { telegramSender.sendStatus(any(), any(), any()) }
    }

    @Test
    fun queuesRetryWithNewStatusMessage() {
        val source = DownloadJob(id = 1, telegramUserId = 300, telegramChatId = 100, language = BotLanguage.RU, spec = testSpec())
        val retry = DownloadJob(id = 2, telegramUserId = 300, telegramChatId = 100, telegramStatusMessageId = 500, language = BotLanguage.RU, spec = testSpec())
        every { telegramSender.sendStatus(100, TelegramDownloadStatus.QUEUED, BotLanguage.RU) } returns 500
        every { downloadJobService.createRetryJob(1, 300, 100, 400, 500, PlaylistDeliveryMode.ZIP) } returns retry

        assertEquals(retry, starter.retryPlaylist(source, 300, 400, PlaylistDeliveryMode.ZIP))

        verify { telegramSender.editQueuedJob(MessageAddress.Chat(100, 500), 2, BotLanguage.RU, retry.spec.workloadType, 1, any()) }
    }

    private fun start(
        outputType: OutputType,
        messageAddress: MessageAddress = MessageAddress.Chat(100, 500),
    ) {
        starter.start(
            telegramUserId = 300,
            telegramChatId = 100,
            telegramUpdateId = 400,
            telegramRequestMessageId = 200,
            messageAddress = messageAddress,
            spec = spec(outputType),
        )
    }

    private fun spec(outputType: OutputType): SinglePlan {
        return SinglePlan(
            source = SourceRequest(
                originalUrl = URL,
                normalizedUrl = URL,
                platform = DownloadPlatform.YOUTUBE,
                formatSelector = "format",
                presetName = "preset",
            ),
            cacheKey = "video",
            outputType = outputType,
        )
    }

    private fun createdJob(command: CreateDownloadJobCommand): DownloadJob = DownloadJob(
        id = 1,
        telegramUserId = command.telegramUserId,
        telegramChatId = command.telegramChatId,
        telegramStatusMessageId = command.telegramStatusMessageId,
        telegramInlineMessageId = command.telegramInlineMessageId,
        language = command.language,
        spec = testSpec(),
    )

    private companion object {
        private const val URL = "https://example.com/video"
    }
}
