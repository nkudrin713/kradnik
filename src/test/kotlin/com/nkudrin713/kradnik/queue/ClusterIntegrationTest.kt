package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.KradnikApplication
import com.nkudrin713.kradnik.admin.ClusterSnapshots
import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.queue.worker.ClusterRuntime
import com.nkudrin713.kradnik.queue.worker.DownloadQueueWorker
import com.nkudrin713.kradnik.queue.worker.openSession
import com.nkudrin713.kradnik.telegram.handler.TelegramPollingService
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Testcontainers(disabledWithoutDocker = true)
class ClusterIntegrationTest {
    @Container
    val postgres = PostgreSQLContainer("postgres:17-alpine")

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val sends = AtomicInteger()
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)

    private fun open(role: String, directory: Path): ConfigurableApplicationContext {
        val url = "http://127.0.0.1:${server.address.port}"
        return SpringApplicationBuilder(KradnikApplication::class.java).web(WebApplicationType.NONE).run(
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--telegram.bot.token=123456:local",
            "--telegram.bot.api-url=$url/bot",
            "--telegram.bot.file-api-url=$url/file/bot",
            "--download.work-dir=$directory",
            "--download.workers=1",
            "--download.playlist-workers=0",
            "--download.worker-delay-ms=60000",
            "--download.drain-ms=100",
            "--telemetry.enabled=true",
            "--kradnik.role=$role",
        )
    }

    @Test
    fun liveWorkersShareQueueAndRecoverNotifications(@TempDir directory: Path) {
        server.createContext("/") { exchange ->
            val result = when (exchange.requestURI.path.substringAfterLast('/')) {
                "getUpdates" -> {
                    CountDownLatch(1).await(100, TimeUnit.MILLISECONDS)
                    "[]"
                }

                "sendVideo" -> {
                    if (sends.incrementAndGet() == 1) {
                        started.countDown()
                        release.await(30, TimeUnit.SECONDS)
                    }
                    """{"message_id":22,"video":{"file_id":"cached"}}"""
                }

                else -> "true"
            }
            val body = """{"ok":true,"result":$result}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            open("BOT", directory).use { bot ->
                assertTrue(bot.getBeansOfType(DownloadQueueWorker::class.java).isEmpty())
                bot.environment.openSession().use { other ->
                    other.createStatement().executeQuery("SELECT pg_try_advisory_lock(7262824436563969)").use {
                        assertTrue(it.next() && !it.getBoolean(1))
                    }
                }
                val jobs = bot.getBean(JobStore::class.java)
                val jdbc = bot.getBean(JdbcTemplate::class.java)
                val plan = testSpec().copy(cacheKey = "cluster")
                fun enqueue(id: Long) = assertNotNull(jobs.insert(CreateDownloadJobCommand(JobRecipient(id, id), spec = plan)))
                enqueue(1)
                val seed = assertNotNull(jobs.claimNext(DownloadWorkloadType.SINGLE))
                assertTrue(jobs.complete(seed.claim, "cached"))
                open("WORKER", directory).use { one ->
                    assertTrue(one.getBeansOfType(TelegramPollingService::class.java).isEmpty())
                    await { one.getBean(ClusterRuntime::class.java).listening }
                    val listener = "kradnik-listener-${one.getBean(JobStore::class.java).instanceId}"
                    val disconnected = jdbc.queryForObject(
                        "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = ?",
                        Boolean::class.java,
                        listener,
                    )
                    assertEquals(true, disconnected)
                    await { !one.getBean(ClusterRuntime::class.java).listening }
                    val first = enqueue(2)
                    assertTrue(started.await(10, TimeUnit.SECONDS))
                    assertEquals(true, jdbc.queryForObject("SELECT delivery_pending FROM download_jobs WHERE id = ?", Boolean::class.java, first.id))
                    one.getBean(ClusterRuntime::class.java).validate(true)
                    one.getBean(ClusterSnapshots::class.java).publish()
                    open("WORKER", directory).use { two ->
                        open("WORKER", directory).use { three ->
                            assertEquals(DownloadJobStatus.PROCESSING, jobs.statusOf(first.id))
                            assertTrue(jobs.cancelByUser(first.id, 2))
                            await { one.getBean(ActiveDownloadRegistry::class.java).snapshot().isEmpty() }
                            release.countDown()
                            val batch = (3L..32L).map { enqueue(it) }
                            await { jdbc.queryForObject("SELECT count(*) FROM download_jobs WHERE status = 'completed'", Int::class.java) == batch.size + 1 }
                            assertTrue(two.getBean(ClusterRuntime::class.java).listening)
                            assertTrue(three.getBean(ClusterRuntime::class.java).listening)
                        }
                    }
                    val last = enqueue(33)
                    await { jobs.statusOf(last.id) == DownloadJobStatus.COMPLETED }
                    assertEquals(32, sends.get())
                    assertEquals(DownloadJobStatus.CANCELLED_BY_USER, jobs.statusOf(first.id))
                }
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Cluster condition timed out" }
            Thread.sleep(25)
        }
    }
}
