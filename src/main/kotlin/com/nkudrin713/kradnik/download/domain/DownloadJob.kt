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

/** Persistent request and queue state. Audio metadata is local to one processing call; full-post text survives retries. */
class DownloadJob(
    val spec: DownloadPlan,
    var id: Long? = null,
    val recipient: JobRecipient,
    val statusAddress: MessageAddress? = null,
    val telegramUpdateId: Int? = null,
    var retryOfJobId: Long? = null,
    var status: DownloadJobStatus = DownloadJobStatus.QUEUED,
    var playlistResults: List<PlaylistAudioResult> = emptyList(),
    var telegramFileId: String? = null,
    var errorMessage: String? = null,
    var createdAt: Instant? = null,
    var updatedAt: Instant? = null,
    var completedAt: Instant? = null,
    var startedAt: Instant? = null,
) {
    fun singlePlan(): SinglePlan = requireNotNull(spec as? SinglePlan) { "Expected a single download" }
    fun playlistPlan(): PlaylistPlan = requireNotNull(spec as? PlaylistPlan) { "Expected a playlist" }

    fun requiredId(): Long = requireNotNull(id)
}
