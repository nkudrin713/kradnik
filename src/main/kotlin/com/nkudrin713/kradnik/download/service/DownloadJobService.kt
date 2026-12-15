package com.nkudrin713.kradnik.download.service

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadPlan
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.identity.ResultKeyFactory
import com.nkudrin713.kradnik.download.playlist.PlaylistRetrySelection
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Short database transactions; external calls always happen after these methods return. */
@Service
class DownloadJobService(private val jobs: JobStore) {
    fun createJob(command: CreateDownloadJobCommand): DownloadJob? {
        val spec = when (val plan = command.spec) {
            is SinglePlan -> plan.copy(cacheKey = ResultKeyFactory.forNewJob(plan.cacheKey, plan.outputType))
            is PlaylistPlan -> plan
        }
        return jobs.insert(command.copy(spec = spec))
    }

    @Transactional(readOnly = true)
    fun retrySource(jobId: Long, telegramUserId: Long, telegramChatId: Long): DownloadJob? {
        val job = jobs.findById(jobId) ?: return null
        return job.takeIf { it.canRetry(telegramUserId, telegramChatId) }
    }

    /** Locks the source job so repeated callbacks cannot create duplicate retry jobs. */
    @Transactional
    fun createRetryJob(
        sourceJobId: Long,
        telegramUserId: Long,
        telegramChatId: Long,
        telegramUpdateId: Int,
        telegramStatusMessageId: Int,
        deliveryMode: PlaylistDeliveryMode,
    ): DownloadJob? {
        val source = jobs.lockRetrySource(sourceJobId) ?: return null
        if (!source.canRetry(telegramUserId, telegramChatId)) return null
        val playlist = source.playlistPlan()
        if (deliveryMode == PlaylistDeliveryMode.ZIP && playlist.deliveryMode != PlaylistDeliveryMode.ZIP) return null
        val entries = PlaylistRetrySelection.entries(playlist.entries, source.playlistResults)
        val spec = playlist.copy(
            cacheKey = if (deliveryMode == PlaylistDeliveryMode.ZIP) playlist.cacheKey else playlist.cacheKey.removeSuffix(":zip"),
            entries = entries,
            deliveryMode = deliveryMode,
        )
        return createJob(
            CreateDownloadJobCommand(
                recipient = source.recipient,
                statusAddress = MessageAddress.Chat(telegramChatId, telegramStatusMessageId),
                telegramUpdateId = telegramUpdateId,
                retryOfJobId = sourceJobId,
                spec = spec,
            ),
        )
    }

    private fun DownloadJob.canRetry(telegramUserId: Long, telegramChatId: Long): Boolean {
        return recipient.userId == telegramUserId &&
            recipient.chatId == telegramChatId &&
            statusAddress !is MessageAddress.Inline &&
            spec is PlaylistPlan &&
            status in setOf(DownloadJobStatus.COMPLETED, DownloadJobStatus.FAILED) &&
            PlaylistRetrySelection.entries(spec.entries, playlistResults).isNotEmpty()
    }
}

data class CreateDownloadJobCommand(
    val recipient: JobRecipient,
    val statusAddress: MessageAddress? = null,
    val telegramUpdateId: Int? = null,
    val retryOfJobId: Long? = null,
    val spec: DownloadPlan,
)
