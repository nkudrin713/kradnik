package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.request.BaseRequest
import com.pengrad.telegrambot.request.EditMessageText
import com.pengrad.telegrambot.request.PinChatMessage
import com.pengrad.telegrambot.request.SendMessage
import com.pengrad.telegrambot.request.UnpinChatMessage
import com.pengrad.telegrambot.response.BaseResponse
import com.pengrad.telegrambot.response.SendResponse
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test

class TelegramDonationSenderTest {
    private val bot: TelegramBot = mockk()
    private val sender = TelegramDonationSender(TelegramApiClient(bot), telegramMessages())

    @Test
    fun sendsDonationMessage() {
        val requests = mutableListOf<BaseRequest<*, *>>()
        every { bot.execute(capture(requests)) } returns sendResponse()

        sender.sendMessage(100, "https://example.com/donate")

        val request = requests.single() as SendMessage
        request.getParameters().containsKey("reply_markup") shouldBe true
        request.getParameters()["text"] shouldBe "❤️ Kradnik remains free.\n\n" +
            "This is a tip jar for anyone who wants to add some fuel to the project.\n" +
            "Donations pay for hosting, new features, and the developer’s peace of mind.\n" +
            "I promise not to spend them on beer or cigarettes.\n\n" +
            "Thank you for helping the bot stay alive."
    }

    @Test
    fun createsAndPinsDonationMessage() {
        val requests = mutableListOf<BaseRequest<*, *>>()
        every { bot.execute(capture(requests)) } returnsMany listOf(sendResponse(), okResponse())

        sender.sendPin("@channel", "https://example.com/donate") shouldBe 10

        requests[0] as SendMessage
        requests[1] as PinChatMessage
    }

    @Test
    fun updatesAndRepinsDonationMessage() {
        val requests = mutableListOf<BaseRequest<*, *>>()
        every { bot.execute(capture(requests)) } returnsMany listOf(okResponse(), okResponse(), okResponse())

        sender.updatePin("@channel", 10, "https://example.com/donate")

        requests[0] as EditMessageText
        requests[1] as UnpinChatMessage
        requests[2] as PinChatMessage
    }

    @Test
    fun repinsWhenDonationMessageIsUnchanged() {
        val requests = mutableListOf<BaseRequest<*, *>>()
        every { bot.execute(capture(requests)) } returnsMany listOf(
            messageNotModifiedResponse(),
            okResponse(),
            okResponse(),
        )

        sender.updatePin("@channel", 10, "https://example.com/donate")

        requests[1] as UnpinChatMessage
        requests[2] as PinChatMessage
    }

    private fun okResponse(): BaseResponse {
        return mockk {
            every { isOk } returns true
        }
    }

    private fun sendResponse(): SendResponse {
        return mockk {
            every { isOk } returns true
            every { message() } returns mockk<Message> {
                every { messageId() } returns 10
            }
        }
    }

    private fun messageNotModifiedResponse(): BaseResponse {
        return mockk {
            every { isOk } returns false
            every { errorCode() } returns 400
            every { description() } returns "Bad Request: message is not modified"
            every { parameters() } returns null
        }
    }
}
