package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.download.DownloadPlan
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.PlaylistItemState
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.ResultKeyFactory
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.retryableEntries
import com.nkudrin713.kradnik.telegram.MessageAddress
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
            cacheKey = if (deliveryMode == PlaylistDeliveryMode.ZIP) playlist.cacheKey else ResultKeyFactory.playlistAudio(playlist.cacheKey),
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
        return spec.entries.retryableEntries(playlistResults, resume = spec.deliveryMode == PlaylistDeliveryMode.AUDIO_MESSAGES && status == DownloadJobStatus.FAILED)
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
