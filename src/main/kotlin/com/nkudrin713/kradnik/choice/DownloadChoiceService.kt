package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.download.DownloadPlan
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.ResultKeyFactory
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.queue.CreateDownloadJobCommand
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.DownloadJobService
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.source.PlatformAvailability
import com.nkudrin713.kradnik.telegram.MessageAddress
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Stores [DownloadChoiceSession] snapshots and serializes callback selection with a database row lock.
 * Ownership, menu identity, option availability, and single-selection rules are checked before
 * [DownloadChoiceHandler][com.nkudrin713.kradnik.telegram.handler.DownloadChoiceHandler] starts a job.
 */
@Service
class DownloadChoiceService(
    private val repository: DownloadChoiceSessionRepository,
    private val messages: Messages,
    private val clock: Clock,
    private val jobs: DownloadJobService,
    private val admission: PlatformAvailability,
    @param:Value($$"${download.choice-session-ttl:30m}")
    private val consumedSessionTtl: Duration = Duration.ofMinutes(30),
    @param:Value($$"${download.choice-session-max-age:30d}")
    private val unselectedSessionMaxAge: Duration = Duration.ofDays(30),
    @param:Value("\${kradnik.role:ALL}") private val role: String = "ALL",
) {
    init {
        require(consumedSessionTtl.isPositive) { "download.choice-session-ttl must be positive" }
        require(unselectedSessionMaxAge.isPositive) { "download.choice-session-max-age must be positive" }
    }

    @Transactional
    fun create(command: CreateDownloadChoiceSessionCommand, plan: DownloadChoicePlan): DownloadChoiceSession = save(command, options = plan.options.toList())

    @Transactional
    fun createRetry(command: CreateDownloadChoiceSessionCommand, url: String): DownloadChoiceSession = save(command, retryUrl = url)

    @Transactional
    fun createDownloadRetry(command: CreateDownloadChoiceSessionCommand, spec: DownloadPlan): DownloadChoiceSession {
        val option = DownloadChoiceOptionSnapshot(
            key = REPEAT_LAST_OPTION_KEY,
            label = messages.text(command.recipient.language, MessageKey.ACTION_REPEAT_LAST),
            sizeBytes = null,
            approximateSize = false,
            available = true,
            unavailableReason = null,
            spec = spec,
            automatic = command.recipient.automatic,
        )
        return save(command, options = listOf(option))
    }

    private fun save(
        command: CreateDownloadChoiceSessionCommand,
        options: List<DownloadChoiceOptionSnapshot> = emptyList(),
        retryUrl: String? = null,
    ): DownloadChoiceSession {
        val session = DownloadChoiceSession(
            token = command.token ?: UUID.randomUUID(),
            telegramUserId = command.recipient.userId,
            telegramChatId = command.recipient.chatId,
            telegramUpdateId = command.telegramUpdateId,
            telegramRequestMessageId = command.recipient.requestMessageId ?: 0,
            telegramMenuMessageId = (command.address as? MessageAddress.Chat)?.messageId,
            telegramInlineMessageId = (command.address as? MessageAddress.Inline)?.inlineMessageId,
            language = command.recipient.language,
            options = options,
            retryUrl = retryUrl,
            cleanupAfter = clock.instant().plus(consumedSessionTtl),
        )
        return repository.save(DownloadChoiceSessionEntity(session)).snapshot()
    }

    /** Retry and cancellation claim the menu immediately. Downloads wait for the status message. */
    @Transactional
    fun select(command: SelectDownloadChoiceCommand): DownloadChoiceSelection {
        val session = when (command.optionKey) {
            REPEAT_LAST_OPTION_KEY, CANCEL_OPTION_KEY -> repository.findForUpdate(command.token)
            else -> repository.findByToken(command.token)
        } ?: return DownloadChoiceSelection.Invalid
        val now = clock.instant()
        return when (val selection = validate(session.snapshot(), command, now)) {
            is DownloadChoiceSelection.Retry -> {
                session.consume(now)
                selection.copy(session = session.snapshot())
            }

            is DownloadChoiceSelection.Cancelled -> {
                session.consume(now)
                selection
            }

            else -> selection
        }
    }

    @Transactional
    fun enqueue(ready: DownloadChoiceSelection.Ready, status: MessageAddress): DownloadJob? {
        val session = repository.findForUpdate(ready.command.token) ?: return null
        val now = clock.instant()
        val current = validate(session.snapshot(), ready.command, now) as? DownloadChoiceSelection.Ready ?: return null
        if (current.option != ready.option || session.telegramUpdateId != ready.session.telegramUpdateId) return null
        when (status) {
            is MessageAddress.Chat -> if (session.telegramInlineMessageId != null || status.chatId != session.telegramChatId) return null
            is MessageAddress.Inline -> if (status.inlineMessageId != session.telegramInlineMessageId) return null
        }
        admission.requireEnabled(current.option.spec.platform)
        val job = jobs.createJob(
            CreateDownloadJobCommand(
                recipient = JobRecipient(session.telegramUserId, session.telegramChatId, session.telegramRequestMessageId, session.language, current.option.automatic),
                statusAddress = status,
                telegramUpdateId = if (current.option.key == REPEAT_LAST_OPTION_KEY) ready.command.callbackUpdateId else session.telegramUpdateId,
                spec = current.option.spec,
            ),
        ) ?: return null
        session.consume(now)
        return job
    }

    fun enqueueAutomatic(command: CreateDownloadChoiceSessionCommand, option: DownloadChoiceOptionSnapshot, subtitles: Boolean): DownloadJob? {
        val plan = option.spec as SinglePlan
        require(option.available && command.address is MessageAddress.Chat && command.recipient.userId == command.address.chatId)
        admission.requireEnabled(plan.platform)
        return jobs.createJob(
            CreateDownloadJobCommand(
                recipient = command.recipient.copy(automatic = true),
                statusAddress = command.address,
                telegramUpdateId = command.telegramUpdateId,
                spec = if (subtitles && option.supportsSubtitles && plan.outputType == OutputType.VIDEO) plan.withSubtitles() else plan,
            ),
        )
    }

    private fun SinglePlan.withSubtitles() = copy(subtitles = true, cacheKey = ResultKeyFactory.subtitles(cacheKey))

    private fun validate(session: DownloadChoiceSession, command: SelectDownloadChoiceCommand, now: Instant): DownloadChoiceSelection {
        if (session.telegramUserId != command.telegramUserId) return DownloadChoiceSelection.NotOwner
        val address = MessageAddress.from(session.telegramChatId, session.telegramMenuMessageId, session.telegramInlineMessageId)
        if (address != command.address) return DownloadChoiceSelection.Invalid
        if (session.selectedAt != null) return DownloadChoiceSelection.AlreadySelected
        if (session.createdAt?.isAfter(now.minus(unselectedSessionMaxAge)) != true) return DownloadChoiceSelection.Invalid
        if (command.optionKey == CANCEL_OPTION_KEY) return DownloadChoiceSelection.Cancelled(session.language)
        if (command.optionKey == REPEAT_LAST_OPTION_KEY) {
            session.retryUrl?.let { return DownloadChoiceSelection.Retry(session, it) }
        }

        if (command.optionKey == SUBTITLES_ON || command.optionKey == SUBTITLES_OFF) {
            if (session.options.none { it.available && it.supportsSubtitles }) return DownloadChoiceSelection.Invalid
            return DownloadChoiceSelection.Toggle(session, command.optionKey == SUBTITLES_ON)
        }
        val key = command.optionKey.removePrefix(SUBTITLE_PREFIX)
        val original = session.options.firstOrNull { it.key == key } ?: return DownloadChoiceSelection.Invalid
        val option = if (key != command.optionKey) {
            val plan = original.spec as? SinglePlan ?: return DownloadChoiceSelection.Invalid
            if (!original.supportsSubtitles || plan.outputType != OutputType.VIDEO) return DownloadChoiceSelection.Invalid
            original.copy(spec = plan.withSubtitles())
        } else {
            original
        }
        if (!option.available) {
            return DownloadChoiceSelection.Unavailable(
                reason = option.unavailableReason
                    ?: messages.text(session.language, MessageKey.CHOICE_OPTION_UNAVAILABLE),
            )
        }

        if (command.address is MessageAddress.Inline) {
            option.spec.inlineRejection()?.let { return DownloadChoiceSelection.Unavailable(messages.text(session.language, it)) }
        }
        return DownloadChoiceSelection.Ready(
            command = command,
            session = session,
            option = option,
        )
    }

    private fun DownloadPlan.inlineRejection(): MessageKey? = when (this) {
        is PlaylistPlan -> MessageKey.ERROR_PLAYLIST_DIRECT_CHAT_ONLY

        is SinglePlan -> when {
            outputType == OutputType.IMAGES -> MessageKey.ERROR_IMAGES_DIRECT_CHAT_ONLY
            outputType == OutputType.POST || !postText.isNullOrBlank() -> MessageKey.ERROR_POST_DIRECT_CHAT_ONLY
            else -> null
        }
    }

    // Compare retry claims at the same precision as PostgreSQL timestamps.
    private fun DownloadChoiceSessionEntity.consume(now: Instant) {
        selectedAt = now.truncatedTo(ChronoUnit.MICROS)
        cleanupAfter = now.plus(consumedSessionTtl)
    }

    /** Only a failed attempt to reopen a menu needs compensation. */
    @Transactional
    fun releaseRetry(retry: DownloadChoiceSelection.Retry) {
        val session = repository.findForUpdate(retry.session.token) ?: return
        if (session.retryUrl != retry.url || session.selectedAt != retry.session.selectedAt) return
        session.selectedAt = null
    }

    /**
     * Deletes selected or cancelled sessions past their cleanup deadline and unused menus past their maximum age.
     * Removes database rows only; Telegram menu messages are left unchanged.
     */
    @Scheduled(fixedDelayString = $$"${download.choice-session-cleanup-delay-ms:600000}")
    @Transactional
    fun deleteExpiredSessions() {
        if (role == "WORKER") return
        val now = clock.instant()
        repository.deleteConsumed(now)
        repository.deleteExpiredUnselected(now.minus(unselectedSessionMaxAge))
    }
}

data class CreateDownloadChoiceSessionCommand(
    val recipient: JobRecipient,
    val telegramUpdateId: Int,
    val address: MessageAddress,
    val token: UUID? = null,
)

data class SelectDownloadChoiceCommand(
    val token: UUID,
    val optionKey: String,
    val telegramUserId: Long,
    val address: MessageAddress,
    val callbackUpdateId: Int,
)

sealed interface DownloadChoiceSelection {
    data class Cancelled(val language: BotLanguage) : DownloadChoiceSelection

    data class Toggle(val session: DownloadChoiceSession, val enabled: Boolean) : DownloadChoiceSelection

    data class Retry(val session: DownloadChoiceSession, val url: String) : DownloadChoiceSelection

    data class Ready(
        val command: SelectDownloadChoiceCommand,
        val session: DownloadChoiceSession,
        val option: DownloadChoiceOptionSnapshot,
    ) : DownloadChoiceSelection

    data class Unavailable(val reason: String) : DownloadChoiceSelection

    data object NotOwner : DownloadChoiceSelection

    data object AlreadySelected : DownloadChoiceSelection

    data object Invalid : DownloadChoiceSelection
}
