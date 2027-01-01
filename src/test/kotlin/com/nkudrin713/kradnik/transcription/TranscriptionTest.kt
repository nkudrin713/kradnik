package com.nkudrin713.kradnik.transcription

import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.speech.SpeechRecognizer
import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.Update
import com.pengrad.telegrambot.request.GetChatAdministrators
import com.pengrad.telegrambot.request.GetMe
import com.pengrad.telegrambot.response.GetChatAdministratorsResponse
import com.pengrad.telegrambot.response.GetMeResponse
import com.pengrad.telegrambot.utility.BotUtils
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TranscriptionTest {
    private val store = mockk<TranscriptionStore>(relaxed = true)
    private val api = mockk<TelegramApiClient>(relaxed = true)
    private val config = TelegramBotProperties("123:test", transcription = true)
    private val handler = GroupTranscriptionHandler(store, api, config, telegramMessages())

    private fun message(fields: String, type: String = "supergroup") = BotUtils.fromJson(
        """{"message_id":10,"date":45,"chat":{"id":-1,"type":"$type"},"from":{"id":77,"is_bot":false,"language_code":"ru"},$fields}""",
        Message::class.java,
    )

    @Test
    fun onlyCirclesReceiveAnAudioLeadIn(@TempDir dir: Path) = runTest {
        val runner = mockk<ProcessRunner>()
        val commands = mutableListOf<Command>()
        coEvery { runner.run(capture(commands)) } returns ProcessExecutionResult(false, 0)
        val speech = SpeechRecognizer(runner)
        Files.write(dir.resolve("speech.pcm"), ByteArray(32000))
        speech.recognize(dir.resolve("input"), dir)
        speech.recognize(dir.resolve("input"), dir, videoNote = true)
        assertFalse("adelay=300:all=1" in commands[0].args)
        assertTrue("adelay=300:all=1" in commands[2].args)
        assertTrue("--text" in commands[3].args)
        Files.newByteChannel(dir.resolve("speech.pcm"), java.nio.file.StandardOpenOption.WRITE).use {
            it.position(19_200_000).write(java.nio.ByteBuffer.wrap(byteArrayOf(0)))
        }
        assertFailsWith<IllegalStateException> { speech.recognize(dir.resolve("input"), dir) }
        assertEquals(5, commands.size)
    }

    @Test
    fun globalOffClearsOutstandingJobsAndIgnoresNewMedia() {
        val off = GroupTranscriptionHandler(store, api, config.copy(transcription = false), telegramMessages())
        off.onPollingStart()
        off.incoming(message(""""voice":{"file_id":"a","duration":42}"""))
        verify(exactly = 1) { store.cancelPending() }
        verify(exactly = 0) { store.enqueue(any(), any()) }
    }

    @Test
    fun filtersBeforeEnqueue() {
        val voice = """"voice":{"file_id":"a","duration":42}"""
        val circle = """"video_note":{"file_id":"b","duration":25},"is_topic_message":true,"message_thread_id":19"""
        handler.incoming(message(voice))
        handler.incoming(message(circle, "group"))
        verify { store.enqueue(Recording(-1, 10, null, "a", "voice", false, BotLanguage.RU), 45) }
        verify { store.enqueue(Recording(-1, 10, 19, "b", "video_notes", false, BotLanguage.RU), 45) }
        listOf("audio", "document", "video").forEach {
            handler.incoming(message(""""$it":{"file_id":"song","mime_type":"audio/ogg"}"""))
        }
        handler.incoming(message(voice, "private"))
        handler.incoming(message(circle, "channel"))
        handler.incoming(message("""$voice,"is_automatic_forward":true"""))
        handler.incoming(message("""$voice,"sender_chat":{"id":-99}"""))
        handler.incoming(message(voice.replace("42", "601")))
        handler.incoming(message(""""voice":{"file_id":"big","file_size":20000001}"""))
        verify(exactly = 2) { store.enqueue(any(), any()) }
    }

    @Test
    fun routesOnlyOurCommandsAndLinks() {
        coEvery { api.executeIo(any<GetMe>()) } returns BotUtils.fromJson(
            """{"ok":true,"result":{"id":123,"username":"test_bot"}}""",
            GetMeResponse::class.java,
        )
        assertNull(handler.groupText(message(""""text":"hello"""")))
        assertNull(handler.groupText(message(""""text":"/settings@other_bot"""")))
        assertEquals("/settings", handler.groupText(message(""""text":"/settings@TEST_BOT"""")))
        assertEquals("https://example.com", handler.groupText(message(""""text":"https://example.com"""")))
    }

    @Test
    fun membershipAndAdminOnlyCallbacks() {
        val event = BotUtils.fromJson(
            """{"my_chat_member":{"chat":{"id":-1,"type":"group"},"from":{"id":77},"date":30,
                "old_chat_member":{"status":"left"},"new_chat_member":{"status":"administrator"}}}""",
            Update::class.java,
        )
        every { store.membership(-1, true, true, 30) } returns GroupSettings(true, true, 3)
        handler.membership(event.myChatMember())
        verify { store.membership(-1, true, true, 30) }
        val callback = BotUtils.fromJson(
            """{"callback_query":{"id":"c","from":{"id":77},"data":"gt:off:3",
                "message":{"date":60,"chat":{"id":-1,"type":"supergroup"},"from":{"id":123},"message_id":9}}}""",
            Update::class.java,
        ).callbackQuery()
        fun admins(id: Long) = BotUtils.fromJson(
            """{"ok":true,"result":[{"status":"creator","user":{"id":$id}}]}""",
            GetChatAdministratorsResponse::class.java,
        )
        coEvery { api.executeIo(any<GetChatAdministrators>()) } returns admins(88) andThen admins(77)
        handler.callback(callback)
        verify(exactly = 0) { store.change(any(), any(), any()) }
        handler.callback(callback)
        verify(exactly = 1) { store.change(-1, 3, false) }
    }

    @Test
    fun localPathsAreRestrictedToOwnReadOnlyMedia(@TempDir root: Path) {
        val dir = Files.createDirectory(root.resolve("voice"))
        Files.writeString(dir.resolve("a.oga"), "test")
        Files.createSymbolicLink(dir.resolve("sym"), dir.resolve("a.oga"))
        val prefix = "/var/lib/telegram-bot-api/123:test/voice/"
        assertEquals("test", localMedia(root, config.token, "voice", prefix + "a.oga").bufferedReader().use { it.readText() })
        listOf("../a.oga", "sym", "sub/file", ".", "..").forEach {
            assertFailsWith<IllegalArgumentException> { localMedia(root, config.token, "voice", prefix + it) }
        }
        assertFailsWith<IllegalArgumentException> { localMedia(root, "different", "voice", prefix + "a.oga") }
    }

    @Test
    fun longRepliesStayInTopicAndKeepUtf16Boundaries() {
        val r = Recording(-1, 10, 33, "f", "voice", true, BotLanguage.RU)
        val text = "🎙".repeat(4300)
        val requests = replies(r, "Title", text)
        assertEquals(3, requests.size)
        val restored = requests.joinToString("") {
            val params = it.parameters
            val body = params["text"].toString()
            assertTrue(body.length <= 4096 && !body.last().isHighSurrogate())
            assertEquals(33L, params["message_thread_id"])
            assertEquals(true, params["protect_content"])
            assertEquals(true, params["disable_notification"])
            assertTrue(BotUtils.toJson(params["reply_parameters"]).contains("\"allow_sending_without_reply\":false"))
            body.substringAfter("\n\n")
        }
        assertEquals(text, restored)
    }
}
