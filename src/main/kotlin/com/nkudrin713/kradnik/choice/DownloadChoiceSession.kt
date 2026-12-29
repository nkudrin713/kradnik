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
data class DownloadChoiceSession(
    @Id
    val token: UUID = UUID.randomUUID(),

    @Column(name = "telegram_user_id", nullable = false)
    val telegramUserId: Long = 0,

    @Column(name = "telegram_chat_id", nullable = false)
    val telegramChatId: Long = 0,

    @Column(name = "telegram_update_id", nullable = false)
    val telegramUpdateId: Int = 0,

    @Column(name = "telegram_request_message_id", nullable = false)
    val telegramRequestMessageId: Int = 0,

    @Column(name = "telegram_menu_message_id")
    val telegramMenuMessageId: Int? = null,

    @Column(name = "telegram_inline_message_id")
    val telegramInlineMessageId: String? = null,

    @Convert(converter = BotLanguageConverter::class)
    @Column(nullable = false)
    val language: BotLanguage = BotLanguage.EN,

    @Convert(converter = DownloadChoiceOptionsJsonConverter::class)
    @Column(name = "options_json", nullable = false)
    val options: List<DownloadChoiceOptionSnapshot> = emptyList(),

    @Column(name = "retry_url")
    val retryUrl: String? = null,

    @Column(name = "expires_at", nullable = false)
    val cleanupAfter: Instant = Instant.EPOCH,

    @Column(name = "selected_at")
    val selectedAt: Instant? = null,

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    val createdAt: Instant? = null,
)

interface DownloadChoiceSessionRepository : JpaRepository<DownloadChoiceSession, UUID> {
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

    fun findByToken(token: UUID): DownloadChoiceSession?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT session FROM DownloadChoiceSession session WHERE session.token = :token")
    fun findForUpdate(token: UUID): DownloadChoiceSession?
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
