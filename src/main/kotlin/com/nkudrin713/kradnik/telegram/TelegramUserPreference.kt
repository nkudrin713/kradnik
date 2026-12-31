package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.BotLanguageConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.UpdateTimestamp
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

@Entity
@Table(name = "telegram_user_preferences")
class TelegramUserPreference(
    @Id
    @Column(name = "telegram_user_id")
    var telegramUserId: Long = 0,

    @Convert(converter = BotLanguageConverter::class)
    @Column(nullable = false)
    var language: BotLanguage = BotLanguage.EN,

    @Enumerated(EnumType.STRING)
    @Column(name = "download_mode", nullable = false)
    var downloadMode: DownloadMode = DownloadMode.ASK,

    @Column(name = "subtitles_enabled", nullable = false)
    var subtitlesEnabled: Boolean = false,

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant? = null,
)

interface TelegramUserPreferenceRepository : JpaRepository<TelegramUserPreference, Long>

@Service
class TelegramUserPreferenceService(
    private val repository: TelegramUserPreferenceRepository,
) {
    @Transactional(readOnly = true)
    fun preferences(telegramUserId: Long): TelegramUserPreference? = repository.findById(telegramUserId).orElse(null)

    @Transactional(readOnly = true)
    fun resolveLanguage(telegramUserId: Long): BotLanguage {
        return preferences(telegramUserId)?.language
            ?: BotLanguage.EN
    }

    @Transactional
    fun selectLanguage(telegramUserId: Long, language: BotLanguage) = update(telegramUserId) { it.language = language }

    @Transactional
    fun selectMode(userId: Long, mode: DownloadMode) = update(userId) { it.downloadMode = mode }

    @Transactional
    fun selectSubtitles(userId: Long, enabled: Boolean) = update(userId) { it.subtitlesEnabled = enabled }

    private fun update(telegramUserId: Long, change: (TelegramUserPreference) -> Unit) {
        val preference = repository.findById(telegramUserId).orElseGet {
            TelegramUserPreference(telegramUserId = telegramUserId)
        }
        change(preference)
        repository.save(preference)
    }
}
