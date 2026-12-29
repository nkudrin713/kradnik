package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistItemState
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.source.SourceRequest
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Repository
@Transactional(readOnly = true)
class JobStore(private val repository: DownloadJobRepository) {
    fun find(request: SinglePlan): String? = repository.findCachedCompletedJob(
        request.cacheKey,
        request.platform.dbValue,
        request.outputType.dbValue,
        request.source.extractor?.formatSelector.orEmpty(),
    )?.telegramFileId

    fun findAudio(keysById: Map<String, String?>, source: SourceRequest): Map<String, String> {
        if (keysById.isEmpty()) return emptyMap()
        val platform = source.ref.platform.dbValue
        val keys = keysById.values.filterNotNull().toSet()
        val singles = if (keys.isEmpty()) emptyMap() else repository.findAudioFiles(platform, keys).associate { it.identity to it.fileId }
        val hits = mutableMapOf<String, String>()
        keysById.forEach { (id, key) -> singles[key]?.let { hits[id] = it } }
        val missing = keysById.keys - hits.keys
        val settings = source.extractor?.takeIf { it.formatSelector.isNotBlank() } ?: return hits
        if (missing.isEmpty()) return hits
        val args = StringListJsonConverter().convertToDatabaseColumn(settings.extraArgs)
        repository.findPlaylistFiles(platform, missing, source.presetName, settings.formatSelector, args)
            .forEach { hits[it.identity] = it.fileId }
        return hits
    }

    @Transactional
    fun insert(command: CreateDownloadJobCommand): DownloadJob? {
        command.telegramUpdateId?.let { updateId ->
            repository.lockTelegramUpdate(updateId)
            if (repository.existsByTelegramUpdateId(updateId)) return null
        }
        return repository.save(DownloadJobEntity.from(command)).toJob()
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun lockRetrySource(jobId: Long): DownloadJob? {
        val source = repository.findForUpdate(jobId) ?: return null
        if (repository.existsByRetryOfJobId(jobId)) return null
        return source.toJob()
    }

    fun findById(jobId: Long) = repository.findById(jobId).orElse(null)?.toJob()

    fun statusOf(jobId: Long) = repository.statusOf(jobId)

    @Transactional
    fun claimNext(workload: DownloadWorkloadType): DownloadJob? {
        repository.lockQueueClaims()
        return repository.claimNext(workload.dbValue)?.toJob()
    }

    fun queuePosition(jobId: Long) = repository.queuePosition(jobId)
    fun queuedJobs() = repository.findQueue(DownloadJobStatus.QUEUED)

    @Transactional
    fun requeueProcessingJobs() = repository.requeueProcessingJobs()

    @Transactional
    fun complete(jobId: Long, receipt: String, adjustedKey: String? = null) = repository.complete(jobId, receipt, adjustedKey) == 1

    @Transactional
    fun fail(jobId: Long, error: String): Boolean {
        // PostgreSQL text cannot contain NUL. Keep the diagnostic boundary outside a surrogate pair.
        val diagnostic = error.take(1000).dropLastWhile { it.isHighSurrogate() }.replace('\u0000', '\uFFFD')
        return repository.fail(jobId, diagnostic) == 1
    }

    @Transactional
    fun cancelByUser(jobId: Long, userId: Long) = repository.cancelByUser(jobId, userId) == 1

    @Transactional
    fun savePlaylistResult(jobId: Long, result: PlaylistAudioResult): Boolean = updatePlaylist(jobId) { results ->
        if (results.any { it.position == result.position }) results else results + result
    }

    @Transactional
    fun savePlaylistFailures(jobId: Long, failures: List<PlaylistAudioResult>): Boolean = updatePlaylist(jobId) {
        failures.filter { it.state == PlaylistItemState.FAILED }
    }

    @Transactional
    fun confirmPlaylistBatch(jobId: Long, positions: Set<Int>): Boolean = updatePlaylist(jobId) { saved ->
        val batch = saved.filter { it.position in positions }
        check(batch.size == positions.size && batch.none { it.state == PlaylistItemState.FAILED }) { "Missing staged playlist track" }
        saved.map { if (it.position in positions) it.copy(state = PlaylistItemState.DELIVERED) else it }
    }

    private fun updatePlaylist(jobId: Long, update: (List<PlaylistAudioResult>) -> List<PlaylistAudioResult>): Boolean {
        val job = repository.findForUpdate(jobId) ?: return false
        if (job.status != DownloadJobStatus.PROCESSING) return false
        job.playlistResults = update(job.playlistResults)
        return true
    }
}
