package com.nkudrin713.kradnik.download.repository

import com.nkudrin713.kradnik.download.delivery.ResultCache
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.service.CreateDownloadJobCommand
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.download.source.SourceRequest
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Repository
class JpaJobStore(private val repository: DownloadJobRepository) :
    JobStore,
    ResultCache {
    @Transactional(readOnly = true)
    override fun find(cacheKey: String): String? = repository.findCachedCompletedJob(cacheKey)?.telegramFileId

    @Transactional(readOnly = true)
    override fun findPlaylistAudio(sourceId: String, source: SourceRequest): String? {
        val settings = source.settings
        val args = StringListJsonConverter().convertToDatabaseColumn(settings.extraArgs)
        return repository.findCachedPlaylistFile(sourceId, settings.presetName, settings.formatSelector, args)
    }

    @Transactional
    override fun insert(command: CreateDownloadJobCommand): DownloadJob? {
        command.telegramUpdateId?.let { updateId ->
            repository.lockTelegramUpdate(updateId)
            if (repository.existsByTelegramUpdateId(updateId)) return null
        }
        return repository.save(DownloadJobEntity.from(command)).toJob()
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockRetrySource(jobId: Long): DownloadJob? {
        val source = repository.findForUpdate(jobId) ?: return null
        if (repository.existsByRetryOfJobId(jobId)) return null
        return source.toJob()
    }

    override fun findById(jobId: Long) = repository.findById(jobId).orElse(null)?.toJob()

    @Transactional(readOnly = true)
    override fun statusOf(jobId: Long) = repository.statusOf(jobId)

    @Transactional
    override fun claimNext(workload: DownloadWorkloadType): DownloadJob? {
        repository.lockQueueClaims()
        return repository.claimNext(workload.dbValue)?.toJob()
    }

    override fun queuePosition(jobId: Long) = repository.queuePosition(jobId)
    override fun findAllByStatusOrderByCreatedAtAscIdAsc(status: DownloadJobStatus) = repository.findAllByStatusOrderByCreatedAtAscIdAsc(status).map(DownloadJobEntity::toJob)

    @Transactional
    override fun requeueProcessingJobs() = repository.requeueProcessingJobs()
    override fun complete(jobId: Long, receipt: String) = repository.complete(jobId, receipt)
    override fun fail(jobId: Long, error: String) = repository.fail(jobId, error)
    override fun cancelByUser(jobId: Long, userId: Long) = repository.cancelByUser(jobId, userId)

    override fun savePlaylistResult(jobId: Long, result: PlaylistAudioResult): Boolean {
        val job = repository.findForUpdate(jobId) ?: return false
        if (job.status != DownloadJobStatus.PROCESSING) return false
        if (job.playlistResults.any { it.position == result.position }) return true
        job.playlistResults = job.playlistResults + result
        return true
    }

    override fun savePlaylistFailures(jobId: Long, failures: List<PlaylistAudioResult>): Boolean {
        val job = repository.findForUpdate(jobId) ?: return false
        if (job.status != DownloadJobStatus.PROCESSING) return false
        job.playlistResults = failures.filter { it.fileId == null }
        return true
    }
}
