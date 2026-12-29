package com.nkudrin713.kradnik.choice

import com.fasterxml.jackson.module.kotlin.readValue
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.BotLanguageConverter
import com.nkudrin713.kradnik.queue.SavedDownloadJson
import jakarta.persistence.AttributeConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Converter
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.util.UUID

/**
 * Persists the exact options rendered by
 * [DownloadChoiceCoordinator][com.nkudrin713.kradnik.telegram.handler.DownloadChoiceCoordinator].
 * [DownloadChoiceService] locks the row to validate callback ownership and allow only one active selection;
 * unselected menus have a finite lifetime, while consumed rows become eligible for cleanup after [cleanupAfter].
 */
@Entity(name = "DownloadChoiceSession")
@Table(name = "download_choice_sessions")
class DownloadChoiceSessionEntity(session: DownloadChoiceSession) {
    @Id
    var token: UUID = session.token

    @Column(name = "telegram_user_id", nullable = false)
    var telegramUserId: Long = session.telegramUserId

    @Column(name = "telegram_chat_id", nullable = false)
    var telegramChatId: Long = session.telegramChatId

    @Column(name = "telegram_update_id", nullable = false)
    var telegramUpdateId: Int = session.telegramUpdateId

    @Column(name = "telegram_request_message_id", nullable = false)
    var telegramRequestMessageId: Int = session.telegramRequestMessageId

    @Column(name = "telegram_menu_message_id")
    var telegramMenuMessageId: Int? = session.telegramMenuMessageId

    @Column(name = "telegram_inline_message_id")
    var telegramInlineMessageId: String? = session.telegramInlineMessageId

    @Convert(converter = BotLanguageConverter::class)
    @Column(nullable = false)
    var language: BotLanguage = session.language

    @Convert(converter = DownloadChoiceOptionsJsonConverter::class)
    @Column(name = "options_json", nullable = false)
    var options: List<DownloadChoiceOptionSnapshot> = session.options.toList()

    @Column(name = "retry_url")
    var retryUrl: String? = session.retryUrl

    @Column(name = "expires_at", nullable = false)
    var cleanupAfter: Instant = session.cleanupAfter

    @Column(name = "selected_at")
    var selectedAt: Instant? = session.selectedAt

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    var createdAt: Instant? = session.createdAt

    fun snapshot(): DownloadChoiceSession = DownloadChoiceSession(
        token = token,
        telegramUserId = telegramUserId,
        telegramChatId = telegramChatId,
        telegramUpdateId = telegramUpdateId,
        telegramRequestMessageId = telegramRequestMessageId,
        telegramMenuMessageId = telegramMenuMessageId,
        telegramInlineMessageId = telegramInlineMessageId,
        language = language,
        options = options.toList(),
        retryUrl = retryUrl,
        cleanupAfter = cleanupAfter,
        selectedAt = selectedAt,
        createdAt = createdAt,
    )
}

interface DownloadChoiceSessionRepository : JpaRepository<DownloadChoiceSessionEntity, UUID> {
    @Modifying
    @Query(
        "DELETE FROM DownloadChoiceSession session " +
            "WHERE session.selectedAt IS NOT NULL AND session.cleanupAfter <= :cutoff",
    )
    fun deleteConsumed(cutoff: Instant): Int

    @Modifying
    @Query(
        "DELETE FROM DownloadChoiceSession session " +
            "WHERE session.selectedAt IS NULL AND session.createdAt <= :createdBefore",
    )
    fun deleteExpiredUnselected(createdBefore: Instant): Int

    fun findByToken(token: UUID): DownloadChoiceSessionEntity?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT session FROM DownloadChoiceSession session WHERE session.token = :token")
    fun findForUpdate(token: UUID): DownloadChoiceSessionEntity?
}

@Converter
class DownloadChoiceOptionsJsonConverter : AttributeConverter<List<DownloadChoiceOptionSnapshot>, String> {
    private val objectMapper = SavedDownloadJson.mapper

    override fun convertToDatabaseColumn(attribute: List<DownloadChoiceOptionSnapshot>?): String {
        return objectMapper.writeValueAsString(attribute.orEmpty())
    }

    override fun convertToEntityAttribute(dbData: String?): List<DownloadChoiceOptionSnapshot> {
        return dbData?.takeIf { it.isNotBlank() }?.let { objectMapper.readValue(it) } ?: emptyList()
    }
}
