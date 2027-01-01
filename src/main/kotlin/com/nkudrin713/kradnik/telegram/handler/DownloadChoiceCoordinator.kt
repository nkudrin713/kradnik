package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.CreateDownloadChoiceSessionCommand
import com.nkudrin713.kradnik.choice.DownloadChoicePlanner
import com.nkudrin713.kradnik.choice.DownloadChoicePlanningException
import com.nkudrin713.kradnik.choice.DownloadChoiceService
import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.UnsupportedUrlException
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.observability.BotTelemetry
import com.nkudrin713.kradnik.observability.RuntimeError
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.PlatformDisabledException
import com.nkudrin713.kradnik.source.UnsupportedPlatformException
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.sender.TelegramDownloadStatus
import com.nkudrin713.kradnik.telegram.sender.TelegramSender
import com.nkudrin713.kradnik.telegram.sender.failureMessage
import com.nkudrin713.kradnik.telegram.sender.messageKey
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource

/**
 * Starts extraction alongside Telegram delivery. The listener persists the address before confirming the update.
 * [DownloadChoicePlanner] builds the menu, [DownloadChoiceService] persists the rendered snapshot, and
 * [TelegramSender] replaces the status message with callbacks tied to that session; failures replace it with safe copy.
 */
@Component
class DownloadChoiceCoordinator(
    private val planner: DownloadChoicePlanner,
    private val sessionService: DownloadChoiceService,
    private val telegramSender: TelegramSender,
    private val messages: Messages,
    private val starter: TelegramDownloadStarter,
    private val runtime: BotTelemetry = BotTelemetry.NONE,
    private val database: org.springframework.jdbc.core.JdbcTemplate? = null,
    @org.springframework.beans.factory.annotation.Value("\${kradnik.role:ALL}") private val role: String = "ALL",
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val executor = ThreadPoolExecutor(
        2,
        2,
        0,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(32),
        { task -> Thread(task, "download-choice-worker") },
        ThreadPoolExecutor.AbortPolicy(),
    )

    init {
        if (role != "WORKER") repeat(2) { runtime.register("metadata-${it + 1}", "metadata") }
    }

    @PreDestroy
    fun shutdown() {
        runtime.metadataQueue(-executor.shutdownNow().size)
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                logger.warn("Metadata workers did not stop within 30 seconds")
            } else {
                repeat(2) { runtime.state("metadata-${it + 1}", "STOPPED") }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun prepare(command: PrepareDownloadChoiceCommand) {
        if (database?.queryForObject(
                "SELECT EXISTS (SELECT FROM pending_menus WHERE update_id = ? UNION ALL SELECT FROM download_choice_sessions WHERE telegram_update_id = ? UNION ALL SELECT FROM download_jobs WHERE telegram_update_id = ?)",
                Boolean::class.java,
                command.telegramUpdateId,
                command.telegramUpdateId,
                command.telegramUpdateId,
            ) == true
        ) {
            return
        }
        val cached = if (command.guestQueryId == null && command.mode == DownloadMode.ASK) planner.cached(command.url, command.language) else null
        if (cached != null && cached.options.any { it.available }) {
            val start = TimeSource.Monotonic.markNow()
            val token = UUID.randomUUID()
            val messageId = telegramSender.sendDownloadChoice(command.telegramChatId, command.telegramRequestMessageId, token, cached, command.language, command.subtitles)
            val sent = start.elapsedNow()
            val address = MessageAddress.Chat(command.telegramChatId, messageId)
            // Polling is sequential. Bind the real message ID before the listener can process callbacks.
            try {
                sessionService.create(command.sessionCommand(address).copy(token = token), cached)
                logger.info("Menu cache=hit platform={} sendMs={} totalMs={}", cached.options.first().spec.platform, sent.inWholeMilliseconds, start.elapsedNow().inWholeMilliseconds)
            } catch (error: Exception) {
                logger.warn("Cached menu persistence failed", error)
                showFailure(command, address, messages.text(command.language, MessageKey.ERROR_CHOICE_PREPARATION))
            }
            return
        }
        submit(command) { sendStatus(command) }
    }

    private fun sendStatus(command: PrepareDownloadChoiceCommand): MessageAddress = command.guestQueryId
        ?.let {
            telegramSender.answerGuestMessage(
                guestQueryId = it,
                text = messages.text(command.language, TelegramDownloadStatus.ANALYZING.message),
                language = command.language,
            )
        }
        ?: MessageAddress.Chat(
            chatId = command.telegramChatId,
            messageId = telegramSender.sendStatus(
                chatId = command.telegramChatId,
                status = if (command.mode != DownloadMode.ASK && command.telegramChatId == command.telegramUserId) {
                    TelegramDownloadStatus.QUEUED
                } else {
                    TelegramDownloadStatus.ANALYZING
                },
                language = command.language,
                replyToMessageId = command.telegramRequestMessageId,
            ),
        )

    fun prepareAgain(command: PrepareDownloadChoiceCommand, messageAddress: MessageAddress) {
        submit(command) {
            telegramSender.editStatus(messageAddress, TelegramDownloadStatus.ANALYZING, command.language)
            messageAddress
        }
    }

    private fun submit(command: PrepareDownloadChoiceCommand, publish: () -> MessageAddress) {
        val pending = CompletableDeferred<MessageAddress>()
        val accepted = dispatch(command, pending)
        try {
            val address = publish()
            if (!savePending(command, address)) return
            pending.complete(address)
            if (!accepted) reject(command, address)
        } finally {
            if (!pending.isCompleted) pending.cancel()
        }
    }

    private fun savePending(command: PrepareDownloadChoiceCommand, messageAddress: MessageAddress): Boolean {
        val inserted = database?.update(
            "INSERT INTO pending_menus(update_id, command_json, message_id, inline_id) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
            command.telegramUpdateId,
            com.nkudrin713.kradnik.queue.SavedDownloadJson.mapper.writeValueAsString(command.copy(guestQueryId = null)),
            (messageAddress as? MessageAddress.Chat)?.messageId,
            (messageAddress as? MessageAddress.Inline)?.inlineMessageId,
        )
        return inserted != 0
    }

    fun resumePending() {
        database?.query("SELECT * FROM pending_menus ORDER BY created_at") { row, _ ->
            val command = com.nkudrin713.kradnik.queue.SavedDownloadJson.mapper.readValue(row.getString("command_json"), PrepareDownloadChoiceCommand::class.java)
            val address = MessageAddress.from(command.telegramChatId, row.getObject("message_id") as Int?, row.getString("inline_id"))
            requireNotNull(address)
            if (database.queryForObject("SELECT EXISTS (SELECT FROM download_jobs WHERE telegram_update_id = ?)", Boolean::class.java, command.telegramUpdateId) == true) {
                finished(command)
            } else if (!dispatch(command, CompletableDeferred(address))) {
                reject(command, address)
            }
        }
    }

    private fun finished(command: PrepareDownloadChoiceCommand) {
        database?.update("DELETE FROM pending_menus WHERE update_id = ?", command.telegramUpdateId)
    }

    private fun reject(command: PrepareDownloadChoiceCommand, address: MessageAddress) {
        showFailure(command, address, messages.text(command.language, MessageKey.ERROR_CHOICE_PREPARATION))
        finished(command)
    }

    private fun dispatch(command: PrepareDownloadChoiceCommand, pending: CompletableDeferred<MessageAddress>): Boolean {
        val start = TimeSource.Monotonic.markNow()
        runtime.metadataQueue(1)
        try {
            executor.execute {
                val id = runtime.metadataStarted()
                try {
                    runBlocking {
                        val task = coroutineContext.job
                        pending.invokeOnCompletion { if (it != null) task.cancel() }
                        preparePending(command, pending, start)
                    }
                    finished(command)
                } catch (_: CancellationException) {
                    // Publication failed or a duplicate update already owns this request.
                } finally {
                    id?.let { runtime.state(it, "IDLE") }
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            runtime.metadataQueue(-1)
            runtime.error(RuntimeError.METADATA_REJECTED)
            return false
        }
    }

    internal suspend fun prepareAsync(command: PrepareDownloadChoiceCommand, messageAddress: MessageAddress) {
        preparePending(command, CompletableDeferred(messageAddress), TimeSource.Monotonic.markNow())
    }

    private suspend fun preparePending(
        command: PrepareDownloadChoiceCommand,
        pending: CompletableDeferred<MessageAddress>,
        start: kotlin.time.TimeMark,
    ) {
        val queued = start.elapsedNow()
        try {
            val plan = planner.plan(command.url, command.language)
            val planned = start.elapsedNow()
            val messageAddress = pending.await()
            val ready = start.elapsedNow()
            if (plan.options.none { it.available }) {
                val reason = plan.options.firstNotNullOfOrNull { it.unavailableReason } ?: messages.text(command.language, MessageKey.ERROR_NO_OPTIONS)
                return showFailure(command, messageAddress, reason)
            }
            val mode = if (messageAddress is MessageAddress.Chat && messageAddress.chatId == command.telegramUserId && plan.mediaInfo.playlistCount == null) command.mode else DownloadMode.ASK
            val selected = mode.resolve(plan.options)
            if (selected != null) {
                val job = withContext(Dispatchers.IO) {
                    sessionService.enqueueAutomatic(command.sessionCommand(messageAddress), selected, command.subtitles)
                }
                if (job != null) starter.showQueuedStatus(job)
                return
            }
            val session = withContext(Dispatchers.IO) { sessionService.create(command.sessionCommand(messageAddress), plan) }
            val saved = start.elapsedNow()
            telegramSender.editDownloadChoice(
                address = messageAddress,
                sessionToken = session.token,
                mediaInfo = plan.mediaInfo,
                options = session.options,
                language = session.language,
                subtitles = command.subtitles,
                fallback = mode != DownloadMode.ASK,
            )
            val done = start.elapsedNow()
            logger.info(
                "Menu cache=lookup platform={} queueMs={} planMs={} waitStatusMs={} saveMs={} editMs={} totalMs={}",
                plan.options.first().spec.platform,
                queued.inWholeMilliseconds,
                (planned - queued).inWholeMilliseconds,
                (ready - planned).inWholeMilliseconds,
                (saved - ready).inWholeMilliseconds,
                (done - saved).inWholeMilliseconds,
                done.inWholeMilliseconds,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: PlatformDisabledException) {
            showFailure(command, pending.await(), error.userMessage(command.language))
        } catch (error: Exception) {
            runtime.error(RuntimeError.METADATA)
            logger.warn(
                "Download choice preparation failed: chatId={}, updateId={}",
                command.telegramChatId,
                command.telegramUpdateId,
                error,
            )
            showFailure(command, pending.await(), error.userMessage(command.language))
        }
    }

    private fun PrepareDownloadChoiceCommand.sessionCommand(address: MessageAddress) = CreateDownloadChoiceSessionCommand(
        JobRecipient(telegramUserId, telegramChatId, telegramRequestMessageId, language),
        telegramUpdateId,
        address,
    )

    private fun showFailure(command: PrepareDownloadChoiceCommand, address: MessageAddress, text: String) {
        val session = try {
            sessionService.createRetry(command.sessionCommand(address), command.url)
        } catch (error: Exception) {
            logger.warn("Retry button persistence failed", error)
            telegramSender.editMessage(address, text)
            return
        }
        telegramSender.editFailure(address, text, session.token, command.language)
    }

    private fun Exception.userMessage(language: BotLanguage): String {
        return when (this) {
            is DownloadChoicePlanningException -> messages.text(language, messageKey())

            is DownloadFailure -> messages.text(language, failureMessage(reason))

            is PlatformDisabledException -> messages.text(language, MessageKey.ERROR_PLATFORM_DISABLED, platform.displayName)

            is UnsupportedPlatformException -> messages.text(
                language,
                MessageKey.ERROR_UNSUPPORTED_PLATFORM,
                DownloadPlatform.entries.joinToString(", ") { it.displayName },
            )

            is UnsupportedUrlException -> messages.text(language, MessageKey.ERROR_UNSUPPORTED_URL)

            else -> messages.text(language, MessageKey.ERROR_CHOICE_PREPARATION)
        }
    }
}

data class PrepareDownloadChoiceCommand(
    val telegramUserId: Long,
    val telegramChatId: Long,
    val telegramUpdateId: Int,
    val telegramRequestMessageId: Int,
    val url: String,
    val language: BotLanguage,
    val guestQueryId: String? = null,
    val mode: DownloadMode = DownloadMode.ASK,
    val subtitles: Boolean = false,
)
