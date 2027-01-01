package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.queue.worker.openSession
import com.nkudrin713.kradnik.transcription.GroupTranscriptionHandler
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.UpdatesListener
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Registers the long-polling listener and routes updates sequentially through [TelegramUpdateHandler].
 * It confirms only through the last successful handler call; a failure stops the batch and leaves the current and
 * later updates available for Telegram redelivery. [stop] removes the listener during application shutdown.
 */
@Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'\${kradnik.role:ALL}' != 'WORKER'")
class TelegramPollingService(
    private val bot: TelegramBot,
    private val updateHandler: TelegramUpdateHandler,
    private val environment: org.springframework.core.env.Environment? = null,
    private val coordinator: DownloadChoiceCoordinator? = null,
    private val groups: GroupTranscriptionHandler? = null,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    private val guard = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()

    @Volatile
    private var connection: java.sql.Connection? = null

    fun ownsPolling() = connection != null

    @PostConstruct
    fun start() {
        if (environment != null) {
            acquire()
        }
        try {
            groups?.onPollingStart()
            coordinator?.resumePending()
            register()
            if (environment != null) guard.scheduleWithFixedDelay(::checkLock, 2, 2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    private fun acquire() {
        val session = requireNotNull(environment).openSession()
        try {
            session.createStatement().use { statement ->
                statement.executeQuery("SELECT pg_try_advisory_lock(7262824436563969)").use {
                    check(it.next() && it.getBoolean(1)) { "Another BOT owns long polling" }
                }
            }
            connection = session
        } catch (error: Exception) {
            session.close()
            throw error
        }
    }

    @Synchronized
    private fun checkLock() {
        if (guard.isShutdown || runCatching { connection?.isValid(2) == true }.getOrDefault(false)) return
        val previous = connection
        connection = null
        bot.removeGetUpdatesListener()
        runCatching { previous?.close() }
        try {
            acquire()
            register()
        } catch (error: Exception) {
            runCatching { connection?.close() }
            connection = null
            log.warn("Polling paused until BOT lock is available", error)
        }
    }

    private fun register() {
        val owner = connection
        bot.setUpdatesListener { updates ->
            var lastConfirmedUpdateId = UpdatesListener.CONFIRMED_UPDATES_NONE
            for (update in updates) {
                if (guard.isShutdown || connection !== owner) break
                try {
                    updateHandler.handle(update)
                    lastConfirmedUpdateId = update.updateId()
                } catch (error: Exception) {
                    log.error("Failed to handle Telegram update: updateId={}", update.updateId(), error)
                    break
                }
            }

            lastConfirmedUpdateId
        }
    }

    @PreDestroy
    @Synchronized
    fun stop() {
        guard.shutdownNow()
        val previous = connection
        connection = null
        try {
            bot.removeGetUpdatesListener()
        } finally {
            previous?.close()
        }
    }
}
