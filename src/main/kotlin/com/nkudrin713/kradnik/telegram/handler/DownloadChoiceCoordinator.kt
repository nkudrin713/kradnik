package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.choice.CreateDownloadChoiceSessionCommand
import com.nkudrin713.kradnik.choice.DownloadChoicePlanner
import com.nkudrin713.kradnik.choice.DownloadChoicePlanningException
import com.nkudrin713.kradnik.choice.DownloadChoiceService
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Moves catalog extraction off [TelegramPollingService]'s listener thread after publishing an analyzing status.
 * [DownloadChoicePlanner] builds the menu, [DownloadChoiceService] persists the rendered snapshot, and
 * [TelegramSender] replaces the status message with callbacks tied to that session; failures replace it with safe copy.
 */
@Component
class DownloadChoiceCoordinator(
    private val planner: DownloadChoicePlanner,
    private val sessionService: DownloadChoiceService,
    private val telegramSender: TelegramSender,
    private val messages: Messages,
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
                "SELECT EXISTS (SELECT FROM pending_menus WHERE update_id = ? UNION ALL SELECT FROM download_choice_sessions WHERE telegram_update_id = ?)",
                Boolean::class.java,
                command.telegramUpdateId,
                command.telegramUpdateId,
            ) == true
        ) {
            return
        }
        val messageAddress = command.guestQueryId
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
                    status = TelegramDownloadStatus.ANALYZING,
                    language = command.language,
                    replyToMessageId = command.telegramRequestMessageId,
                ),
            )
        submit(command, messageAddress)
    }

    fun prepareAgain(command: PrepareDownloadChoiceCommand, messageAddress: MessageAddress) {
        telegramSender.editStatus(messageAddress, TelegramDownloadStatus.ANALYZING, command.language)
        submit(command, messageAddress)
    }

    private fun submit(command: PrepareDownloadChoiceCommand, messageAddress: MessageAddress) {
        val inserted = database?.update(
            "INSERT INTO pending_menus(update_id, command_json, message_id, inline_id) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
            command.telegramUpdateId,
            com.nkudrin713.kradnik.queue.SavedDownloadJson.mapper.writeValueAsString(command.copy(guestQueryId = null)),
            (messageAddress as? MessageAddress.Chat)?.messageId,
            (messageAddress as? MessageAddress.Inline)?.inlineMessageId,
        )
        if (inserted != 0) dispatch(command, messageAddress)
    }

    fun resumePending() {
        database?.query("SELECT * FROM pending_menus ORDER BY created_at") { row, _ ->
            val command = com.nkudrin713.kradnik.queue.SavedDownloadJson.mapper.readValue(row.getString("command_json"), PrepareDownloadChoiceCommand::class.java)
            val address = MessageAddress.from(command.telegramChatId, row.getObject("message_id") as Int?, row.getString("inline_id"))
            dispatch(command, requireNotNull(address))
        }
    }

    private fun finished(command: PrepareDownloadChoiceCommand) {
        database?.update("DELETE FROM pending_menus WHERE update_id = ?", command.telegramUpdateId)
    }

    private fun dispatch(command: PrepareDownloadChoiceCommand, messageAddress: MessageAddress) {
        runtime.metadataQueue(1)
        try {
            executor.execute {
                val id = runtime.metadataStarted()
                try {
                    runBlocking { prepareAsync(command, messageAddress) }
                    finished(command)
                } finally {
                    id?.let { runtime.state(it, "IDLE") }
                }
            }
        } catch (error: RejectedExecutionException) {
            runtime.metadataQueue(-1)
            runtime.error(RuntimeError.METADATA_REJECTED)
            showFailure(command, messageAddress, messages.text(command.language, MessageKey.ERROR_CHOICE_PREPARATION))
            finished(command)
        }
    }

    internal suspend fun prepareAsync(
        command: PrepareDownloadChoiceCommand,
        messageAddress: MessageAddress,
    ) {
        try {
            val plan = planner.plan(command.url, command.language)
            val session = withContext(Dispatchers.IO) { sessionService.create(command.sessionCommand(messageAddress), plan) }
            telegramSender.editDownloadChoice(
                address = messageAddress,
                sessionToken = session.token,
                mediaInfo = plan.mediaInfo,
                options = session.options,
                language = session.language,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: PlatformDisabledException) {
            showFailure(command, messageAddress, error.userMessage(command.language))
        } catch (error: Exception) {
            runtime.error(RuntimeError.METADATA)
            logger.warn(
                "Download choice preparation failed: chatId={}, updateId={}",
                command.telegramChatId,
                command.telegramUpdateId,
                error,
            )
            showFailure(command, messageAddress, error.userMessage(command.language))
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
)
