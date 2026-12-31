package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.queue.JobClaim
import com.nkudrin713.kradnik.queue.JobStore
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.model.ResponseParameters
import com.pengrad.telegrambot.request.SendMessage
import com.pengrad.telegrambot.response.SendResponse
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFailsWith

class TelegramApiClientTest {
    private val bot: TelegramBot = mockk()
    private val client = TelegramApiClient(bot)

    @Test
    fun returnsSuccessfulResponse() {
        val response: SendResponse = mockk {
            every { isOk } returns true
        }
        every { bot.execute(any<SendMessage>()) } returns response

        client.execute(SendMessage(100, "text")) shouldBe response
    }

    @Test
    fun classifiesRateLimitAsOther() = runTest {
        every { bot.execute(any<SendMessage>()) } returns failedResponse(
            errorCode = 429,
            description = "Too Many Requests",
        )

        val error = assertFailsWith<TelegramSendException> {
            client.execute(SendMessage(100, "text"))
        }

        error.kind shouldBe TelegramSendFailureKind.OTHER
    }

    @Test
    fun classifiesInvalidFileId() {
        every { bot.execute(any<SendMessage>()) } returns failedResponse(400, "Bad Request: wrong file identifier")

        val error = assertFailsWith<TelegramSendException> {
            client.execute(SendMessage(100, "text"))
        }

        error.kind shouldBe TelegramSendFailureKind.INVALID_CACHED_FILE
    }

    @Test
    fun classifiesPermanentFailureAsOther() {
        every { bot.execute(any<SendMessage>()) } returns failedResponse(403, "Forbidden")

        val error = assertFailsWith<TelegramSendException> {
            client.execute(SendMessage(100, "text"))
        }

        error.kind shouldBe TelegramSendFailureKind.OTHER
        error.message shouldBe "Telegram send failed: code=403, description=Forbidden"
    }

    @Test
    fun classifiesMalformedSuccessfulResponseAsOther() {
        TelegramSendException("Telegram response does not contain message").kind shouldBe TelegramSendFailureKind.OTHER
    }

    @Test
    fun mediaRequestReturnsCallbackResponse() = runTest {
        val response: SendResponse = mockk { every { isOk } returns true }
        every { bot.execute(any<SendMessage>(), any()) } answers {
            secondArg<com.pengrad.telegrambot.Callback<SendMessage, SendResponse>>()
                .onResponse(firstArg(), response)
            mockk(relaxed = true)
        }
        client.executeIo(SendMessage(100, "text")) shouldBe response
    }

    @Test
    fun cancellingWorkerCancelsTelegramUpload() = runTest {
        val call = mockk<com.pengrad.telegrambot.Cancellable>(relaxed = true)
        every { bot.execute(any<SendMessage>(), any()) } returns call
        val job = launch { client.executeIo(SendMessage(100, "text")) }
        testScheduler.runCurrent()
        job.cancelAndJoin()
        io.mockk.verify(exactly = 1) { call.cancel() }
    }

    @Test
    fun sendRetriesOnlyExplicitRateLimitsAndRechecksOwnership() = runTest {
        val claim = JobClaim(1, UUID.randomUUID())
        val jobs = mockk<JobStore>()
        val throttle = mockk<TelegramThrottle>(relaxed = true)
        val sender = TelegramApiClient(bot, jobs, throttle)
        every { jobs.delivery(claim, true) } returns true
        val ok = mockk<SendResponse> { every { isOk } returns true }
        val responses = ArrayDeque(listOf(failedResponse(429, "Retry"), ok, failedResponse(408, "Timeout"), failedResponse(503, "Unavailable")))
        every { bot.execute(any<SendMessage>(), any()) } answers {
            secondArg<com.pengrad.telegrambot.Callback<SendMessage, SendResponse>>().onResponse(firstArg(), responses.removeFirst())
            mockk(relaxed = true)
        }
        withContext(claim) {
            sender.executeIo(SendMessage(100, "text")) shouldBe ok
            io.mockk.verify(exactly = 2) { jobs.delivery(claim, true) }
            io.mockk.verify(exactly = 1) { throttle.pause(1) }
            repeat(2) {
                assertFailsWith<UnconfirmedDelivery> { sender.executeIo(SendMessage(100, "text")) }
            }
        }
        io.mockk.verify(exactly = 4) { bot.execute(any<SendMessage>(), any()) }
    }

    private fun failedResponse(
        errorCode: Int,
        description: String,
        parameters: ResponseParameters? = null,
    ): SendResponse {
        return mockk {
            every { isOk } returns false
            every { errorCode() } returns errorCode
            every { description() } returns description
            every { parameters() } returns parameters
        }
    }
}
