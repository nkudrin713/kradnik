package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.download.DownloadPlan
import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.telegram.MessageAddress

data class JobClaim(val id: Long, val token: java.util.UUID?) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<JobClaim>
}

data class JobRecipient(
    val userId: Long,
    val chatId: Long,
    val requestMessageId: Int? = null,
    val language: BotLanguage = BotLanguage.EN,
    val automatic: Boolean = false,
)

/** Read-only snapshot. JobStore owns persisted transitions and playlist checkpoints. */
class DownloadJob(
    val spec: DownloadPlan,
    val id: Long,
    val recipient: JobRecipient,
    val statusAddress: MessageAddress? = null,
    val telegramUpdateId: Int? = null,
    val status: DownloadJobStatus = DownloadJobStatus.QUEUED,
    playlistResults: List<PlaylistAudioResult> = emptyList(),
    leaseToken: java.util.UUID? = null,
    val attempt: Int = 0,
) {
    val claim = JobClaim(id, leaseToken)
    val playlistResults: List<PlaylistAudioResult> = playlistResults.toList()

    fun playlistPlan(): PlaylistPlan = requireNotNull(spec as? PlaylistPlan) { "Expected a playlist" }
}

enum class DownloadJobStatus(val dbValue: String) {
    QUEUED("queued"),
    PROCESSING("processing"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED_BY_USER("cancelled_by_user"),
    ;

    companion object {
        fun fromDb(value: String): DownloadJobStatus = entries.firstOrNull { it.dbValue == value }
            ?: throw IllegalArgumentException("Unknown job status: $value")
    }
}

data class QueuedJob(
    val id: Long,
    val statusAddress: MessageAddress?,
    val language: BotLanguage,
    val workloadType: DownloadWorkloadType,
) {
    constructor(id: Long, chatId: Long, messageId: Int?, inlineId: String?, language: BotLanguage, workloadType: DownloadWorkloadType) :
        this(id, MessageAddress.from(chatId, messageId, inlineId), language, workloadType)
}
