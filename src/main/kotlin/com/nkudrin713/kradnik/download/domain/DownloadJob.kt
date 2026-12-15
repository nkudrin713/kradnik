package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.localization.BotLanguage
import java.time.Instant

data class JobRecipient(
    val userId: Long,
    val chatId: Long,
    val requestMessageId: Int? = null,
    val language: BotLanguage = BotLanguage.EN,
)

/** Read-only snapshot. JobStore owns persisted transitions and playlist checkpoints. */
class DownloadJob(
    val spec: DownloadPlan,
    val id: Long,
    val recipient: JobRecipient,
    val statusAddress: MessageAddress? = null,
    val telegramUpdateId: Int? = null,
    val retryOfJobId: Long? = null,
    val status: DownloadJobStatus = DownloadJobStatus.QUEUED,
    playlistResults: List<PlaylistAudioResult> = emptyList(),
    val telegramFileId: String? = null,
    val errorMessage: String? = null,
    val createdAt: Instant? = null,
    val updatedAt: Instant? = null,
    val completedAt: Instant? = null,
    val startedAt: Instant? = null,
) {
    val playlistResults: List<PlaylistAudioResult> = playlistResults.toList()

    fun playlistPlan(): PlaylistPlan = requireNotNull(spec as? PlaylistPlan) { "Expected a playlist" }
}
