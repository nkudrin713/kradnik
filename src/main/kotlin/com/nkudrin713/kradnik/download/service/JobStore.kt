package com.nkudrin713.kradnik.download.service

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.localization.BotLanguage

/** Persistence operations used by job scenarios; locks participate in the caller's short transaction. */
interface JobStore {
    /** Returns null for an update already accepted by another request. */
    fun insert(command: CreateDownloadJobCommand): DownloadJob?
    fun findById(jobId: Long): DownloadJob?
    fun statusOf(jobId: Long): DownloadJobStatus?
    fun lockRetrySource(jobId: Long): DownloadJob?
    fun claimNext(workload: DownloadWorkloadType): DownloadJob?
    fun queuePosition(jobId: Long): Long?
    fun queuedJobs(): List<QueuedJob>

    /** Run once before either pool starts, after the previous instance has stopped. */
    fun requeueProcessingJobs(): Int

    fun complete(jobId: Long, receipt: String, adjustedKey: String? = null): Boolean
    fun fail(jobId: Long, error: String): Boolean
    fun cancelByUser(jobId: Long, userId: Long): Boolean
    fun savePlaylistResult(jobId: Long, result: PlaylistAudioResult): Boolean
    fun confirmPlaylistBatch(jobId: Long, positions: Set<Int>): Boolean
    fun savePlaylistFailures(jobId: Long, failures: List<PlaylistAudioResult>): Boolean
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
