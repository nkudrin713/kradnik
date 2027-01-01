package com.nkudrin713.kradnik.telegram.config

import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.model.BotCommand
import com.pengrad.telegrambot.model.botcommandscope.BotCommandScopeAllPrivateChats
import com.pengrad.telegrambot.request.BaseRequest
import com.pengrad.telegrambot.request.DeleteMyCommands
import com.pengrad.telegrambot.request.SetMyCommands
import com.pengrad.telegrambot.response.BaseResponse
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.springframework.boot.ApplicationArguments
import kotlin.test.Test

class TelegramCommandsInitializerTest {
    private val bot: TelegramBot = mockk()
    private val args: ApplicationArguments = mockk()

    @Test
    fun deletesCommandsBeforeSettingActualListForSupportedScopes() {
        val requests = mutableListOf<BaseRequest<*, *>>()
        every { bot.execute(capture(requests)) } returns okResponse()

        TelegramCommandsInitializer(bot, telegramMessages()).run(args)

        val languages = listOf(null, BotLanguage.EN, BotLanguage.RU)
        val messages = telegramMessages()
        requests.size shouldBe 12
        requests.chunked(2).forEachIndexed { index, pair ->
            pair[0]::class shouldBe DeleteMyCommands::class
            pair[1]::class shouldBe SetMyCommands::class
            val language = languages[index % languages.size]
            pair.forEach { request ->
                val parameters = request.getParameters()
                parameters["language_code"] shouldBe language?.code
                if (index < languages.size) {
                    parameters["scope"] shouldBe null
                } else {
                    parameters["scope"]!!::class shouldBe BotCommandScopeAllPrivateChats::class
                }
            }
            val commands = (pair[1].getParameters()["commands"] as Array<*>).filterIsInstance<BotCommand>()
            commands.map { it.command() } shouldBe listOf("start", "help", "legal", "donate", "settings", "language")
            val locale = language ?: BotLanguage.EN
            commands.first().description() shouldBe messages.text(locale, MessageKey.COMMAND_START)
            commands[4].description() shouldBe messages.text(locale, MessageKey.COMMAND_SETTINGS)
            commands.last().description() shouldBe messages.text(locale, MessageKey.COMMAND_LANGUAGE)
        }
    }

    private fun okResponse(): BaseResponse {
        return mockk {
            every { isOk } returns true
        }
    }
}
