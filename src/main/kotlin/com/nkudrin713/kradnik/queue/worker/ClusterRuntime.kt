package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.queue.ActiveDownloadRegistry
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.source.PlatformAvailability
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
import jakarta.annotation.PreDestroy
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class Role { ALL, BOT, WORKER }

// A session holding LISTEN or a session lock must never be returned to the transaction pool.
internal fun Environment.openSession(name: String = "kradnik") = DriverManager.getConnection(
    getRequiredProperty("spring.datasource.url"),
    java.util.Properties().apply {
        setProperty("ApplicationName", name)
        setProperty("user", getRequiredProperty("spring.datasource.username"))
        setProperty("password", getRequiredProperty("spring.datasource.password"))
        setProperty("connectTimeout", "4")
        setProperty("socketTimeout", "6")
        setProperty("tcpKeepAlive", "true")
    },
)

@Component
class ClusterRuntime(
    private val env: Environment,
    private val jobs: JobStore,
    private val active: ActiveDownloadRegistry,
    private val platforms: PlatformAvailability,
    private val jdbc: JdbcTemplate,
    private val cleaner: WorkDirCleaner,
    private val polling: org.springframework.beans.factory.ObjectProvider<com.nkudrin713.kradnik.telegram.handler.TelegramPollingService>,
    private val worker: org.springframework.beans.factory.ObjectProvider<DownloadQueueWorker>,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val role = Role.valueOf(env.getProperty("kradnik.role", "ALL"))
    private val pool = Executors.newScheduledThreadPool(5)

    @Volatile
    final var listening = false
        private set

    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextRefreshedEvent::class)
    fun start() {
        if (role != Role.BOT && !env.getProperty("download.worker.enabled", Boolean::class.java, true)) return
        logger.info("Starting instance={} role={}", jobs.instanceId, role)
        pool.execute(::listen)
        if (role == Role.BOT) return
        repeatTask(1, active::expire)
        repeatTask(1) { validate(false) }
        repeatTask(15) { validate(true) }
        repeatTask(10) {
            val count = jobs.recoverExpired()
            if (count > 0) logger.warn("Recovered {} expired jobs", count)
        }
        repeatTask(3600, cleaner::cleanInterruptedJobs)
        repeatTask(3600) { jdbc.update("DELETE FROM worker_instances WHERE heartbeat < now() - interval '1 day'") }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent::class)
    fun ready() {
        val path = env.getProperty("kradnik.health-file")?.let { java.nio.file.Path.of(it) } ?: return
        repeatTask(3) {
            if (listening && (role == Role.WORKER || polling.ifAvailable?.ownsPolling() == true) && jdbc.queryForObject("SELECT 1", Int::class.java) == 1) {
                java.nio.file.Files.writeString(path, ProcessHandle.current().pid().toString())
            }
        }
    }

    private fun repeatTask(seconds: Long, action: () -> Unit) {
        pool.scheduleWithFixedDelay({
            try {
                action()
            } catch (error: Exception) {
                logger.warn("Worker maintenance failed", error)
            }
        }, seconds, seconds, TimeUnit.SECONDS)
    }

    internal fun validate(renew: Boolean) {
        val snapshot = active.snapshot()
        if (snapshot.isEmpty()) return
        val start = System.nanoTime()
        val tokens = snapshot.mapNotNull { it.token }
        if (tokens.isEmpty()) return
        val filter = """worker_id = ? AND status = 'processing' AND lease_expires_at > clock_timestamp()
            AND lease_token IN (${tokens.joinToString { "?" }})"""
        val sql = if (renew) {
            "UPDATE download_jobs SET lease_expires_at = clock_timestamp() + interval '60 seconds' WHERE $filter RETURNING lease_token"
        } else {
            "SELECT lease_token FROM download_jobs WHERE $filter"
        }
        val valid = jdbc.queryForList(sql, UUID::class.java, jobs.instanceId, *tokens.toTypedArray()).toSet()
        snapshot.forEach {
            if (renew || it.token !in valid) active.verify(it, it.token in valid, start)
        }
    }

    private fun listen() {
        while (!pool.isShutdown) {
            try {
                env.openSession("kradnik-listener-${jobs.instanceId}").use { connection ->
                    connection.createStatement().use { statement ->
                        for (channel in listOf("job_available", "job_finished", "job_cancelled", "platform_changed")) {
                            statement.execute("LISTEN $channel")
                        }
                    }
                    val pg = connection.unwrap(PGConnection::class.java)
                    platforms.load()
                    worker.ifAvailable?.signal()
                    listening = true
                    while (!pool.isShutdown) {
                        pg.getNotifications(2000)?.forEach {
                            when (it.name) {
                                "job_available" -> worker.ifAvailable?.signal(it.parameter)
                                "platform_changed" -> platforms.load()
                                "job_cancelled" -> it.parameter.toLongOrNull()?.let(active::cancel)
                                else -> worker.ifAvailable?.signal()
                            }
                        }
                        check(connection.isValid(2))
                    }
                }
            } catch (error: Exception) {
                if (!pool.isShutdown) logger.warn("Queue listener disconnected, retrying", error)
            } finally {
                listening = false
            }
            if (!pool.isShutdown) Thread.sleep(2000)
        }
    }

    @PreDestroy
    fun stop() {
        pool.shutdownNow()
    }
}
