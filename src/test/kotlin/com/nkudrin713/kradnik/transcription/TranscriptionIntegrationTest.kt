package com.nkudrin713.kradnik.transcription

import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.config.TelegramBotConfig
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.sun.net.httpserver.HttpServer
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Testcontainers(disabledWithoutDocker = true)
class TranscriptionIntegrationTest {
    private val source by lazy { DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password) }
    private val db by lazy { JdbcTemplate(source) }
    private val tx by lazy { TransactionTemplate(DataSourceTransactionManager(source)) }
    private val store by lazy { TranscriptionStore(db) }
    private val now get() = Instant.now().epochSecond
    private val r = Recording(-1, 1, null, "file", "voice", false, BotLanguage.EN)

    @BeforeEach
    fun prepare() {
        Flyway.configure().dataSource(source).load().migrate()
        db.execute("TRUNCATE transcription_jobs,group_transcription_settings")
    }

    private fun claim() = tx.execute { store.claim() }

    @Test
    fun membershipToggleAndMigrationInvalidateOutstandingWork() {
        tx.executeWithoutResult {
            store.membership(-1, false, true, now)
            assertFalse(store.enqueue(r, now))
            assertTrue(store.membership(-1, true, false, now)!!.enabled)
            assertNull(store.membership(-1, true, false, now))
            assertFalse(store.enqueue(r, now - 400))
            assertTrue(store.enqueue(r, now))
            assertFalse(store.enqueue(r, now))
        }
        val job = assertNotNull(claim())
        assertNull(claim())
        assertTrue(store.renew(job))
        assertFalse(store.change(-1, 1, false))
        assertTrue(store.change(-1, 2, false))
        assertTrue(store.change(-1, 3, true))
        assertFalse(store.renew(job, sending = true))
        store.finish(job, "failed")
        assertTrue(store.change(-1, 4, false))
        store.membership(-1, false, false, now)
        assertFalse(store.membership(-1, true, true, now)!!.enabled)
        tx.executeWithoutResult { store.migrate(-1, -2) }
        assertNull(store.settings(-1))
        assertFalse(store.settings(-2)!!.enabled)
        assertNull(store.membership(-1, true, true, now))
        assertNull(db.queryForObject("SELECT file_id FROM transcription_jobs", String::class.java))
    }

    @Test
    fun gracefulShutdownOnlyReleasesWorkBeforeDelivery() {
        store.membership(-1, true, true, now)
        assertTrue(store.enqueue(r, now))
        val first = assertNotNull(claim())
        store.release(first)
        val retried = assertNotNull(claim())
        assertEquals(first.id, retried.id)
        assertFalse(store.renew(first))
        assertTrue(store.renew(retried, sending = true))
        store.release(retried)
        assertNull(claim())
        store.finish(retried, "unknown")
        assertFalse(store.enqueue(r, now))
    }

    @Test
    fun onlyOneReplicaCanClaimWhileOtherGroupsAreReady() {
        for (chat in listOf(-1L, -2L)) {
            store.membership(chat, true, true, now)
            assertTrue(store.enqueue(r.copy(chat = chat), now))
        }
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(4).use { pool ->
            val attempts = List(4) {
                pool.submit<Transcription?> {
                    start.await()
                    claim()
                }
            }
            start.countDown()
            val job = attempts.mapNotNull { it.get(5, TimeUnit.SECONDS) }.single()
            store.sent(job.recording.chat)
            store.finish(job, "delivered")
            assertTrue(assertNotNull(claim()).recording.chat != job.recording.chat)
        }
    }

    @Test
    fun boundedQueueIsFairAndNeverReplaysAnAmbiguousSend() {
        for (chat in listOf(-1L, -2L)) {
            store.membership(chat, true, true, now)
            repeat(10) { assertTrue(store.enqueue(r.copy(chat = chat, message = it), now)) }
            assertFalse(store.enqueue(r.copy(chat = chat, message = 99), now))
        }
        val first = assertNotNull(claim())
        assertEquals(-1L, first.recording.chat)
        assertTrue(store.renew(first, true))
        db.update("UPDATE transcription_jobs SET lease_until=now()-interval '1 minute' WHERE owner IS NOT NULL")
        val second = assertNotNull(claim())
        assertEquals(-2L, second.recording.chat)
        assertEquals("unknown", db.queryForObject("SELECT status FROM transcription_jobs WHERE id=?", String::class.java, first.id))
        db.update("UPDATE transcription_jobs SET lease_until=now()-interval '1 minute' WHERE owner IS NOT NULL")
        assertNotNull(claim())
        assertFalse(store.renew(second))
        db.update("UPDATE transcription_jobs SET expires_at=now()-interval '1 minute'")
        assertEquals(18, store.expire())
        db.update("UPDATE transcription_jobs SET created_at=now()-interval '3 days'")
        assertEquals(19, store.purge())
    }

    @Test
    fun downloadsFromFileApiAndDeliversOnlyAfterRecognition() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            val method = exchange.requestURI.path.substringAfterLast('/')
            calls += method
            val body = when (method) {
                "getChatMember" -> """{"ok":true,"result":{"status":"administrator"}}"""
                "getFile" -> """{"ok":true,"result":{"file_path":"voice/sample.oga","file_size":3}}"""
                "sample.oga" -> "ogg"
                "sendMessage" -> """{"ok":true,"result":{"message_id":100}}"""
                else -> "unexpected"
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val config = TelegramBotProperties("123:test", "$base/bot", "$base/file/bot", transcription = true)
        val bot = TelegramBotConfig(config).telegramBot()
        val api = TelegramApiClient(bot)
        val runner = mockk<ProcessRunner>()
        var directory: Path? = null
        var cancel = false
        coEvery { runner.run(any()) } coAnswers {
            val command = firstArg<com.nkudrin713.kradnik.process.Command>()
            val dir = requireNotNull(command.workingDir)
            directory = dir
            assertEquals("ogg", Files.readString(dir.resolve("input")))
            if ("ffmpeg" in command.args) {
                Files.writeString(dir.resolve("speech.pcm"), "pcm")
            } else {
                assertTrue("--text" in command.args)
                if (cancel) store.change(-1, 1, false)
                Files.writeString(dir.resolve("speech.txt"), "Hello")
            }
            ProcessExecutionResult(false, 0)
        }
        val worker = TranscriptionWorker(store, TelegramFileDownloader(api, bot, config), api, config, telegramMessages(), runner)
        try {
            store.membership(-1, true, true, now)
            for (id in 1..2) {
                cancel = id == 2
                db.update("UPDATE group_transcription_settings SET next_send=NULL")
                assertTrue(store.enqueue(r.copy(message = id), now))
                runBlocking { worker.process(assertNotNull(claim())) }
                assertEquals(
                    if (cancel) "cancelled" else "delivered",
                    db.queryForObject("SELECT status FROM transcription_jobs WHERE message_id=?", String::class.java, id),
                )
                assertFalse(Files.exists(requireNotNull(directory)))
            }
            assertEquals(listOf("getChatMember", "getFile", "sample.oga", "sendMessage", "getChatMember", "getFile", "sample.oga"), calls)
        } finally {
            worker.stop()
            bot.shutdown()
            server.stop(0)
        }
    }

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17-alpine")
    }
}
