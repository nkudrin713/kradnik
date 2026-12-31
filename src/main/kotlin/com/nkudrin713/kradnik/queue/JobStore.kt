package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistItemState
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.source.SourceRequest
import org.postgresql.util.PSQLException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

private val claimConstraints = setOf("uq_processing_user", "uq_processing_subtitles", "uq_processing_single")

/** hasMore is a hint from the claim statement snapshot. Other replicas can take the remaining work. */
data class ClaimedJob(val job: DownloadJob, val hasMore: Boolean)

@Repository
@Transactional(readOnly = true)
class JobStore(
    private val repository: DownloadJobRepository,
    @org.springframework.beans.factory.annotation.Value($$"${download.cluster-singles:0}") private val singleCapacity: Int = 0,
    @org.springframework.beans.factory.annotation.Value($$"${download.cluster-playlists:0}") private val playlistCapacity: Int = 0,
    @org.springframework.beans.factory.annotation.Value($$"${download.source-group:default}") private val sourceGroup: String = "default",
) {
    init {
        require(singleCapacity >= 0 && playlistCapacity >= 0) { "Cluster capacities cannot be negative" }
    }

    val instanceId = java.util.UUID.randomUUID()

    fun find(request: SinglePlan): String? = repository.findCachedReceipt(
        request.cacheKey,
        request.platform.dbValue,
        request.outputType.dbValue,
        request.source.extractor?.formatSelector.orEmpty(),
    )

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
        repository.findPlaylistFiles(platform, missing.toTypedArray(), source.presetName, settings.formatSelector, args)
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

    fun owns(claim: JobClaim) = repository.owns(claim.id, requireNotNull(claim.token))

    fun statusOf(jobId: Long) = repository.statusOf(jobId)

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun claimNext(workload: DownloadWorkloadType): ClaimedJob? {
        val capacity = if (workload == DownloadWorkloadType.SINGLE) singleCapacity else playlistCapacity
        repeat(3) {
            try {
                return repository.tryClaim(workload.dbValue, instanceId, capacity, sourceGroup)
            } catch (error: DataIntegrityViolationException) {
                // Another transaction claimed a conflicting row after our snapshot. Retry after rollback.
                val cause = error.mostSpecificCause
                if (cause !is PSQLException || cause.sqlState != "23505" || cause.serverErrorMessage?.constraint !in claimConstraints) throw error
            }
        }
        return null
    }

    fun queuePosition(jobId: Long) = repository.queuePosition(jobId)
    fun queuedJobs() = repository.findQueue(DownloadJobStatus.QUEUED)

    @Transactional
    fun recoverExpired() = repository.recoverExpired()

    @Transactional
    fun delivery(claim: JobClaim, pending: Boolean) = repository.delivery(claim.id, requireNotNull(claim.token), pending) == 1

    @Transactional
    fun complete(claim: JobClaim, receipt: String, adjustedKey: String? = null) = repository.complete(claim.id, requireNotNull(claim.token), receipt, adjustedKey) == 1

    @Transactional
    fun fail(claim: JobClaim, error: String): Boolean {
        // PostgreSQL text cannot contain NUL. Keep the diagnostic boundary outside a surrogate pair.
        val diagnostic = error.take(1000).dropLastWhile { it.isHighSurrogate() }.replace('\u0000', '\uFFFD')
        return repository.fail(claim.id, requireNotNull(claim.token), diagnostic) == 1
    }

    @Transactional
    fun cancelByUser(jobId: Long, userId: Long) = repository.cancelByUser(jobId, userId) == 1

    private val playlistJson = PlaylistAudioResultsJsonConverter()

    @Transactional
    fun savePlaylistResult(claim: JobClaim, result: PlaylistAudioResult): Boolean {
        val json = playlistJson.convertToDatabaseColumn(listOf(result))
        return repository.appendPlaylistResult(claim.id, requireNotNull(claim.token), result.position, json) == 1
    }

    @Transactional
    fun savePlaylistFailures(claim: JobClaim, failures: List<PlaylistAudioResult>): Boolean {
        val json = playlistJson.convertToDatabaseColumn(failures.filter { it.state == PlaylistItemState.FAILED })
        return repository.replacePlaylistResults(claim.id, requireNotNull(claim.token), json, confirmed = false) == 1
    }

    @Transactional
    fun confirmPlaylistBatch(claim: JobClaim, positions: Set<Int>): Boolean {
        val token = requireNotNull(claim.token)
        val json = repository.lockPlaylistResults(claim.id, token) ?: return false
        val saved = playlistJson.convertToEntityAttribute(json)
        val batch = saved.filter { it.position in positions }
        check(batch.size == positions.size && batch.none { it.state == PlaylistItemState.FAILED }) { "Missing staged playlist track" }
        val delivered = saved.map { if (it.position in positions) it.copy(state = PlaylistItemState.DELIVERED) else it }
        return repository.replacePlaylistResults(claim.id, token, playlistJson.convertToDatabaseColumn(delivered), confirmed = true) == 1
    }
}
