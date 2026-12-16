package com.nkudrin713.kradnik.download.choice

import com.nkudrin713.kradnik.localization.BotLanguage
import java.time.Instant
import java.util.UUID

/** Read-only menu snapshot. A successful claim returns a new snapshot with its selection time. */
data class DownloadChoiceSession(
    val token: UUID = UUID.randomUUID(),
    val telegramUserId: Long = 0,
    val telegramChatId: Long = 0,
    val telegramUpdateId: Int = 0,
    val telegramRequestMessageId: Int = 0,
    val telegramMenuMessageId: Int? = null,
    val telegramInlineMessageId: String? = null,
    val language: BotLanguage = BotLanguage.EN,
    val options: List<DownloadChoiceOptionSnapshot> = emptyList(),
    val retryUrl: String? = null,
    val cleanupAfter: Instant = Instant.EPOCH,
    val selectedAt: Instant? = null,
    val createdAt: Instant? = null,
)
