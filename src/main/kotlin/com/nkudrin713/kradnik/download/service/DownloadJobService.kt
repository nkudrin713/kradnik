package com.nkudrin713.kradnik.download.service

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadPlan
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistItemState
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
        return job.takeIf { it.retryEntries(telegramUserId, telegramChatId).isNotEmpty() }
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
        val entries = source.retryEntries(telegramUserId, telegramChatId)
        if (entries.isEmpty()) return null
        val playlist = source.playlistPlan()
        if (deliveryMode == PlaylistDeliveryMode.ZIP && playlist.deliveryMode != PlaylistDeliveryMode.ZIP) return null
        val positions = entries.mapTo(mutableSetOf()) { it.position }
        val staged = source.playlistResults.filter { result ->
            result.state == PlaylistItemState.STAGED && result.position in positions
        }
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
                stagedTracks = staged,
            ),
        )
    }

    private fun DownloadJob.retryEntries(telegramUserId: Long, telegramChatId: Long): List<PlaylistAudioEntry> {
        if (recipient.userId != telegramUserId || recipient.chatId != telegramChatId) return emptyList()
        if (statusAddress is MessageAddress.Inline || spec !is PlaylistPlan) return emptyList()
        if (status != DownloadJobStatus.COMPLETED && status != DownloadJobStatus.FAILED) return emptyList()
        return PlaylistRetrySelection.entries(this)
    }
}

data class CreateDownloadJobCommand(
    val recipient: JobRecipient,
    val statusAddress: MessageAddress? = null,
    val telegramUpdateId: Int? = null,
    val retryOfJobId: Long? = null,
    val spec: DownloadPlan,
    val stagedTracks: List<PlaylistAudioResult> = emptyList(),
)
