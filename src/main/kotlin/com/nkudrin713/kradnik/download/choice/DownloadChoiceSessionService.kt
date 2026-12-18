package com.nkudrin713.kradnik.download.choice

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadPlan
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.SourceAdmission
import com.nkudrin713.kradnik.download.service.CreateDownloadJobCommand
import com.nkudrin713.kradnik.download.service.DownloadJobService
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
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
class DownloadChoiceSessionService(
    private val repository: DownloadChoiceSessionRepository,
    private val messages: Messages,
    private val clock: Clock,
    private val jobs: DownloadJobService,
    private val admission: SourceAdmission,
    @param:Value($$"${download.choice-session-ttl:30m}")
    private val consumedSessionTtl: Duration = Duration.ofMinutes(30),
    @param:Value($$"${download.choice-session-max-age:30d}")
    private val unselectedSessionMaxAge: Duration = Duration.ofDays(30),
) {
    init {
        require(consumedSessionTtl.isPositive) { "download.choice-session-ttl must be positive" }
        require(unselectedSessionMaxAge.isPositive) { "download.choice-session-max-age must be positive" }
    }

    /**
     * Persists the offered options, owner, language, and Telegram message identifiers for later callbacks.
     * Unselected menus expire by creation age; their initial cleanup deadline does not consume the session.
     */
    @Transactional
    fun create(command: CreateDownloadChoiceSessionCommand): DownloadChoiceSession {
        val now = clock.instant()
        return repository.save(
            DownloadChoiceSession(
                telegramUserId = command.telegramUserId,
                telegramChatId = command.telegramChatId,
                telegramUpdateId = command.telegramUpdateId,
                telegramRequestMessageId = command.telegramRequestMessageId,
                telegramMenuMessageId = command.telegramMenuMessageId,
                telegramInlineMessageId = command.telegramInlineMessageId,
                language = command.language,
                options = command.plan.options.toList(),
                cleanupAfter = now.plus(consumedSessionTtl),
            ),
        )
    }

    @Transactional
    fun createRetry(command: CreateDownloadRetryCommand): DownloadChoiceSession = repository.save(
        DownloadChoiceSession(
            telegramUserId = command.telegramUserId,
            telegramChatId = command.telegramChatId,
            telegramUpdateId = command.telegramUpdateId,
            telegramRequestMessageId = command.telegramRequestMessageId,
            telegramMenuMessageId = command.telegramMenuMessageId,
            telegramInlineMessageId = command.telegramInlineMessageId,
            language = command.language,
            retryUrl = command.url,
            cleanupAfter = clock.instant().plus(consumedSessionTtl),
        ),
    )

    /** A retry claims the menu immediately. Downloads wait for the status message before committing it. */
    @Transactional
    fun select(command: SelectDownloadChoiceCommand): DownloadChoiceSelection {
        val session = if (command.optionKey == REPEAT_LAST_OPTION_KEY) repository.findForUpdate(command.token) else repository.find(command.token)
        if (session == null) return DownloadChoiceSelection.Invalid
        val now = clock.instant()
        val selection = validate(session, command, now)
        return if (selection is DownloadChoiceSelection.Retry) selection.copy(session = session.consume(now)) else selection
    }

    @Transactional
    fun enqueue(ready: DownloadChoiceSelection.Ready, status: MessageAddress): DownloadJob? {
        val session = repository.findForUpdate(ready.command.token) ?: return null
        val now = clock.instant()
        val current = validate(session, ready.command, now) as? DownloadChoiceSelection.Ready ?: return null
        if (current.option != ready.option || session.telegramUpdateId != ready.session.telegramUpdateId) return null
        when (status) {
            is MessageAddress.Chat -> if (session.telegramInlineMessageId != null || status.chatId != session.telegramChatId) return null
            is MessageAddress.Inline -> if (status.inlineMessageId != session.telegramInlineMessageId) return null
        }
        admission.requireEnabled(current.option.spec.platform)
        val job = jobs.createJob(
            CreateDownloadJobCommand(
                recipient = JobRecipient(session.telegramUserId, session.telegramChatId, session.telegramRequestMessageId, session.language),
                statusAddress = status,
                telegramUpdateId = session.telegramUpdateId,
                spec = current.option.spec,
            ),
        ) ?: return null
        session.consume(now)
        return job
    }

    private fun validate(session: DownloadChoiceSession, command: SelectDownloadChoiceCommand, now: Instant): DownloadChoiceSelection {
        when (session.rejectionFor(command.telegramUserId, command.telegramChatId, command.telegramMenuMessageId, command.telegramInlineMessageId, now)) {
            SessionRejection.NOT_OWNER -> return DownloadChoiceSelection.NotOwner
            SessionRejection.INVALID -> return DownloadChoiceSelection.Invalid
            SessionRejection.ALREADY_SELECTED -> return DownloadChoiceSelection.AlreadySelected
            null -> Unit
        }

        if (command.optionKey == REPEAT_LAST_OPTION_KEY && session.retryUrl != null) {
            return DownloadChoiceSelection.Retry(session, session.retryUrl)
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
            original.copy(spec = plan.copy(subtitles = true, cacheKey = "${plan.cacheKey}:subs:v2"))
        } else {
            original
        }
        if (!option.available) {
            return DownloadChoiceSelection.Unavailable(
                reason = option.unavailableReason
                    ?: messages.text(session.language, MessageKey.CHOICE_OPTION_UNAVAILABLE),
            )
        }

        if (command.telegramInlineMessageId != null) {
            option.spec.inlineRejection()?.let { return DownloadChoiceSelection.Unavailable(messages.text(session.language, it)) }
        }
        return DownloadChoiceSelection.Ready(
            command = command,
            session = session,
            option = option,
        )
    }

    /**
     * Consumes an unselected menu after validating its owner, originating message, and age under a row lock.
     * Uses the same consumed-session lifetime as [select]; this does not cancel an already enqueued job.
     */
    @Transactional
    fun cancel(command: CancelDownloadChoiceCommand): DownloadChoiceCancellation {
        val session = repository.findForUpdate(command.token)
            ?: return DownloadChoiceCancellation.Invalid
        val now = clock.instant()
        when (session.rejectionFor(command.telegramUserId, command.telegramChatId, command.telegramMenuMessageId, command.telegramInlineMessageId, now)) {
            SessionRejection.NOT_OWNER -> return DownloadChoiceCancellation.NotOwner
            SessionRejection.INVALID -> return DownloadChoiceCancellation.Invalid
            SessionRejection.ALREADY_SELECTED -> return DownloadChoiceCancellation.AlreadySelected
            null -> Unit
        }
        session.consume(now)
        return DownloadChoiceCancellation.Cancelled(session.language)
    }

    private fun DownloadPlan.inlineRejection(): MessageKey? = when (this) {
        is PlaylistPlan -> MessageKey.ERROR_PLAYLIST_DIRECT_CHAT_ONLY

        is SinglePlan -> when {
            outputType == OutputType.IMAGES -> MessageKey.ERROR_IMAGES_DIRECT_CHAT_ONLY
            outputType == OutputType.POST || !postText.isNullOrBlank() -> MessageKey.ERROR_POST_DIRECT_CHAT_ONLY
            else -> null
        }
    }

    private fun DownloadChoiceSession.rejectionFor(userId: Long, chatId: Long?, messageId: Int?, inlineMessageId: String?, now: Instant): SessionRejection? {
        if (telegramUserId != userId) return SessionRejection.NOT_OWNER
        val sameMessage = if (inlineMessageId != null) {
            telegramInlineMessageId == inlineMessageId
        } else {
            telegramInlineMessageId == null && telegramChatId == chatId && telegramMenuMessageId == messageId
        }
        if (!sameMessage) return SessionRejection.INVALID
        if (selectedAt != null) return SessionRejection.ALREADY_SELECTED
        if (createdAt?.isAfter(now.minus(unselectedSessionMaxAge)) != true) return SessionRejection.INVALID
        return null
    }

    // Compare retry claims at the same precision as PostgreSQL timestamps.
    private fun DownloadChoiceSession.consume(now: Instant): DownloadChoiceSession = repository.save(
        copy(selectedAt = now.truncatedTo(ChronoUnit.MICROS), cleanupAfter = now.plus(consumedSessionTtl)),
    )

    private enum class SessionRejection { NOT_OWNER, INVALID, ALREADY_SELECTED }

    /** Only a failed attempt to reopen a menu needs compensation. */
    @Transactional
    fun releaseRetry(retry: DownloadChoiceSelection.Retry) {
        val session = repository.findForUpdate(retry.session.token) ?: return
        if (session.retryUrl != retry.url || session.selectedAt != retry.session.selectedAt) return
        repository.save(session.copy(selectedAt = null))
    }

    /**
     * Deletes selected or cancelled sessions past their cleanup deadline and unused menus past their maximum age.
     * Removes database rows only; Telegram menu messages are left unchanged.
     */
    @Scheduled(fixedDelayString = $$"${download.choice-session-cleanup-delay-ms:600000}")
    @Transactional
    fun deleteExpiredSessions() {
        val now = clock.instant()
        repository.deleteConsumed(now)
        repository.deleteExpiredUnselected(now.minus(unselectedSessionMaxAge))
    }
}

data class CreateDownloadChoiceSessionCommand(
    val telegramUserId: Long,
    val telegramChatId: Long,
    val telegramUpdateId: Int,
    val telegramRequestMessageId: Int,
    val telegramMenuMessageId: Int?,
    val telegramInlineMessageId: String? = null,
    val language: BotLanguage = BotLanguage.EN,
    val plan: DownloadChoicePlan,
)

data class CreateDownloadRetryCommand(
    val telegramUserId: Long,
    val telegramChatId: Long,
    val telegramUpdateId: Int,
    val telegramRequestMessageId: Int,
    val telegramMenuMessageId: Int?,
    val telegramInlineMessageId: String?,
    val language: BotLanguage,
    val url: String,
)

data class SelectDownloadChoiceCommand(
    val token: UUID,
    val optionKey: String,
    val telegramUserId: Long,
    val telegramChatId: Long?,
    val telegramMenuMessageId: Int?,
    val telegramInlineMessageId: String? = null,
)

data class CancelDownloadChoiceCommand(
    val token: UUID,
    val telegramUserId: Long,
    val telegramChatId: Long?,
    val telegramMenuMessageId: Int?,
    val telegramInlineMessageId: String? = null,
)

sealed interface DownloadChoiceCancellation {
    data class Cancelled(val language: BotLanguage) : DownloadChoiceCancellation
    data object NotOwner : DownloadChoiceCancellation
    data object AlreadySelected : DownloadChoiceCancellation
    data object Invalid : DownloadChoiceCancellation
}

sealed interface DownloadChoiceSelection {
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
