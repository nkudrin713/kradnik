package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.admin.AdminRuntime
import com.nkudrin713.kradnik.choice.DownloadChoiceMediaInfo
import com.nkudrin713.kradnik.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.choice.DownloadChoicePlan
import com.nkudrin713.kradnik.choice.DownloadChoicePlanner
import com.nkudrin713.kradnik.choice.DownloadChoiceService
import com.nkudrin713.kradnik.choice.DownloadChoiceSession
import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.PlatformDisabledException
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.sender.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DownloadChoiceCoordinatorTest {
    @Test
    fun automaticChoiceUsesTheExistingStatusAndFallsBackToAManualMenu() = runTest {
        val planner = mockk<DownloadChoicePlanner>()
        val sessions = mockk<DownloadChoiceService>()
        val sender = mockk<TelegramSender>(relaxed = true)
        val starter = mockk<TelegramDownloadStarter>(relaxed = true)
        val coordinator = DownloadChoiceCoordinator(planner, sessions, sender, telegramMessages(), starter)
        val video = DownloadChoiceOptionSnapshot("video_original", "Original", null, false, true, null, testSpec(), true, 720)
        val plan = DownloadChoicePlan(DownloadChoiceMediaInfo("Title", 42), listOf(video))
        val command = PrepareDownloadChoiceCommand(1, 1, 3, 4, "https://youtu.be/id", BotLanguage.RU, mode = DownloadMode.VIDEO_1080, subtitles = true)
        val address = MessageAddress.Chat(1, 5)
        val session = DownloadChoiceSession(options = plan.options, language = BotLanguage.RU)
        coEvery { planner.plan(any(), any()) } returns plan
        every { sender.sendStatus(1, TelegramDownloadStatus.QUEUED, BotLanguage.RU, 4) } returns 5
        every { sessions.enqueueAutomatic(any(), video, true) } returns mockk()
        every { sessions.create(any(), plan) } returns session
        try {
            coordinator.prepare(command)
            verify(timeout = 5000) { starter.showQueuedStatus(any()) }
            verify(exactly = 1) { sender.sendStatus(1, TelegramDownloadStatus.QUEUED, BotLanguage.RU, 4) }
            verify(exactly = 0) { sender.sendStatus(any(), TelegramDownloadStatus.ANALYZING, any(), any()) }
            verify { sessions.enqueueAutomatic(match { it.address == address && it.telegramUpdateId == 3 }, video, true) }
            verify(exactly = 0) { sessions.create(any(), any()) }
            coordinator.prepareAsync(command.copy(mode = DownloadMode.AUDIO), address)
            verify { sender.editDownloadChoice(address, session.token, plan.mediaInfo, plan.options, BotLanguage.RU, true, true) }
            verify(exactly = 1) { sessions.enqueueAutomatic(any(), any(), any()) }
        } finally {
            coordinator.shutdown()
        }
    }

    @Test
    fun sourceFailuresDuringPlanningShowActionableLocalizedMessages() = runTest {
        val planner = mockk<DownloadChoicePlanner>()
        val sessions = mockk<DownloadChoiceService>()
        every { sessions.createRetry(any(), any()) } returns DownloadChoiceSession()
        val sender = mockk<TelegramSender>(relaxed = true)
        val messages = telegramMessages()
        val coordinator = DownloadChoiceCoordinator(planner, sessions, sender, messages, mockk())
        val statuses = mapOf(
            DownloadFailureReason.FORMAT_UNAVAILABLE to MessageKey.STATUS_FORMAT_UNAVAILABLE,
            DownloadFailureReason.AUTHENTICATION_REQUIRED to MessageKey.STATUS_AUTHENTICATION_REQUIRED,
            DownloadFailureReason.SOURCE_UNAVAILABLE to MessageKey.STATUS_SOURCE_UNAVAILABLE,
            DownloadFailureReason.SOURCE_RATE_LIMITED to MessageKey.STATUS_SOURCE_RATE_LIMITED,
            DownloadFailureReason.SOURCE_REQUEST_FAILED to MessageKey.STATUS_SOURCE_REQUEST_FAILED,
            DownloadFailureReason.SOURCE_TIMEOUT to MessageKey.STATUS_SOURCE_TIMEOUT,
            DownloadFailureReason.SOURCE_FAILED to MessageKey.STATUS_ERROR,
        )
        try {
            for (language in BotLanguage.entries) {
                for ((reason, key) in statuses) {
                    coEvery { planner.plan(any(), any()) } throws DownloadFailure(reason, "Private diagnostic")
                    coordinator.prepareAsync(
                        PrepareDownloadChoiceCommand(1, 2, 3, 4, "https://youtu.be/id", language),
                        MessageAddress.Inline("inline"),
                    )
                    verify { sender.editFailure(MessageAddress.Inline("inline"), messages.text(language, key), any(), language, null) }
                }
            }
            verify(exactly = 0) { sessions.create(any(), any()) }
        } finally {
            coordinator.shutdown()
        }
    }

    @Test
    fun disabledServiceShowsLocalizedMessageWithoutCountingMetadataFailure() = runTest {
        val planner = mockk<DownloadChoicePlanner>()
        val sessions = mockk<DownloadChoiceService>()
        every { sessions.createRetry(any(), any()) } returns DownloadChoiceSession()
        val sender = mockk<TelegramSender>(relaxed = true)
        val runtime = AdminRuntime(true)
        val coordinator = DownloadChoiceCoordinator(planner, sessions, sender, telegramMessages(), mockk(), runtime)
        coEvery { planner.plan(any(), any()) } throws PlatformDisabledException(DownloadPlatform.VK)
        try {
            coordinator.prepareAsync(
                PrepareDownloadChoiceCommand(1, 2, 3, 4, "https://vk.com/video1_2", BotLanguage.RU),
                MessageAddress.Chat(2, 5),
            )

            verify { sender.editFailure(MessageAddress.Chat(2, 5), telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_PLATFORM_DISABLED, "VK"), any(), BotLanguage.RU, null) }
            verify(exactly = 0) { sessions.create(any(), any()) }
            assertEquals(0L, runtime.snapshot().errors.first().counts["METADATA"])
        } finally {
            coordinator.shutdown()
        }
    }

    @Test
    fun cachedReplyBindsSentTokenAndMessageWithoutStatusOrExtraction() {
        val planner = mockk<DownloadChoicePlanner>()
        val sessions = mockk<DownloadChoiceService>()
        val sender = mockk<TelegramSender>()
        val option = DownloadChoiceOptionSnapshot("video_original", "Original", null, false, true, null, testSpec())
        val plan = DownloadChoicePlan(DownloadChoiceMediaInfo("Title", 42), listOf(option))
        val token = io.mockk.slot<UUID>()
        every { planner.cached(any(), any()) } returns plan
        every { sender.sendDownloadChoice(2, 4, capture(token), plan, BotLanguage.EN) } returns 5
        every { sessions.create(any(), plan) } returns DownloadChoiceSession()
        val coordinator = DownloadChoiceCoordinator(planner, sessions, sender, telegramMessages(), mockk())
        try {
            coordinator.prepare(PrepareDownloadChoiceCommand(1, 2, 3, 4, "https://youtu.be/id", BotLanguage.EN))
            verify { sessions.create(match { it.token == token.captured && it.address == MessageAddress.Chat(2, 5) }, plan) }
            coVerify(exactly = 0) { planner.plan(any(), any()) }
        } finally {
            coordinator.shutdown()
        }
    }

    @Test
    fun extractionOverlapsStatusAndIsCancelledWhenSendingFails() {
        val planner = mockk<DownloadChoicePlanner>()
        val sender = mockk<TelegramSender>()
        every { planner.cached(any(), any()) } returns null
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        coEvery { planner.plan(any(), any()) } coAnswers {
            started.countDown()
            try {
                awaitCancellation()
            } finally {
                stopped.countDown()
            }
        }
        every { sender.sendStatus(any(), TelegramDownloadStatus.ANALYZING, any(), any()) } answers {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            error("Unable to publish")
        }
        val coordinator = DownloadChoiceCoordinator(planner, mockk(), sender, telegramMessages(), mockk())
        try {
            assertFailsWith<IllegalStateException> {
                coordinator.prepare(PrepareDownloadChoiceCommand(1, 2, 3, 4, "https://youtu.be/id", BotLanguage.EN))
            }
            assertTrue(stopped.await(5, TimeUnit.SECONDS))
        } finally {
            coordinator.shutdown()
        }
    }

    @Test
    fun boundsPendingMetadataRequestsAndCancelsActiveRequestsOnShutdown() {
        val planner = mockk<DownloadChoicePlanner>()
        val sessions = mockk<DownloadChoiceService>()
        every { sessions.createRetry(any(), any()) } returns DownloadChoiceSession()
        val sender = mockk<TelegramSender>(relaxed = true)
        val messages = mockk<Messages>(relaxed = true)
        every { planner.cached(any(), any()) } returns null
        val started = CountDownLatch(2)
        val stopped = CountDownLatch(2)
        val active = AtomicInteger()
        coEvery { planner.plan(any(), any()) } coAnswers {
            active.incrementAndGet()
            started.countDown()
            try {
                awaitCancellation()
            } finally {
                active.decrementAndGet()
                stopped.countDown()
            }
        }
        every { messages.text(BotLanguage.EN, MessageKey.ERROR_CHOICE_PREPARATION) } returns "Preparation failed"
        val runtime = AdminRuntime(true)
        val coordinator = DownloadChoiceCoordinator(planner, sessions, sender, messages, mockk(), runtime)
        fun request(id: Int) = PrepareDownloadChoiceCommand(
            telegramUserId = 1,
            telegramChatId = 2,
            telegramUpdateId = id,
            telegramRequestMessageId = id,
            url = "https://youtu.be/id",
            language = BotLanguage.EN,
        )
        try {
            coordinator.prepare(request(1))
            coordinator.prepare(request(2))
            assertTrue(started.await(10, TimeUnit.SECONDS))
            for (id in 3..34) coordinator.prepare(request(id))
            coordinator.prepare(request(35))
            assertEquals(2, active.get())
            assertEquals(2, runtime.snapshot().workers.count { it.state == "BUSY" })
            assertEquals(32, runtime.snapshot().metadataQueued)
            assertEquals(1L, runtime.snapshot().errors.first().counts["METADATA_REJECTED"])
            verify(exactly = 1) { sender.editFailure(any(), "Preparation failed", any(), any(), null) }
        } finally {
            coordinator.shutdown()
        }
        assertTrue(stopped.await(10, TimeUnit.SECONDS))
        assertEquals(0, active.get())
        assertEquals(0, runtime.snapshot().metadataQueued)
        assertTrue(runtime.snapshot().workers.all { it.state == "STOPPED" })
        assertEquals(0L, runtime.snapshot().errors.first().counts["METADATA"])
    }
}
