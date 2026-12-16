package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.audio.AudioDownloader
import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.delivery.DeliveryContext
import com.nkudrin713.kradnik.download.delivery.DeliveryResult
import com.nkudrin713.kradnik.download.delivery.PlaylistDelivery
import com.nkudrin713.kradnik.download.delivery.PlaylistTrack
import com.nkudrin713.kradnik.download.delivery.ResultCache
import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistItemState
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.download.service.retryJobDatabaseOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

@Component
class AudioMessagesPlaylistWorkflow(
    private val jobs: JobStore,
    private val entryDownloader: AudioDownloader,
    private val telegramFileSender: PlaylistDelivery,
    private val cache: ResultCache,
    private val workDirCleaner: WorkDirCleaner,
    private val items: PlaylistItems = PlaylistItems(),
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Processes entries without a recorded result using bounded parallelism, then delivers successful audio files.
     * Each entry reuses a cached Telegram file or stages a download and persists its success or failure.
     * Recorded positions, including failures, are skipped on resume; cancellation still propagates.
     *
     * Returns null if the job is no longer processing before delivery.
     * Fails if no successful files remain. Item directories are cleaned after staging; the caller owns [root].
     */
    suspend fun run(jobId: Long, request: PlaylistPlan, completedEntries: List<PlaylistAudioResult>, context: DeliveryContext.Chat, root: Path, progress: JobProgress): DeliveryResult.Playlist? {
        val tracker = PlaylistProgressTracker(request.entries, progress, completedEntries)
        val pending = tracker.pending
        val keys = pending.associate { it.sourceId to entryDownloader.cacheKey(it, request.source) }
        val cached = cache.findAudio(keys, request.source)
        val missing = pending.filterNot { it.sourceId in cached }
        if (missing.isNotEmpty()) {
            try {
                telegramFileSender.checkStorage()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw PlaylistOperationException(DownloadFailureReason.STORAGE_UNAVAILABLE, error)
            }
        }
        val staged = items.map(jobId, pending) { entry ->
            tracker.started(entry)
            val cachedId = cached[entry.sourceId]
            if (cachedId == null) tracker.downloading(missing)
            val result = processEntry(jobId, entry, root, request, cachedId)
            val failure = result.takeIf { it.state == PlaylistItemState.FAILED }
            tracker.finished(entry, failure)
            result.takeIf { failure == null }
        }
        if (jobs.statusOf(jobId) != DownloadJobStatus.PROCESSING) return null
        val successful = (tracker.ready + staged).sortedBy { it.position }
        if (successful.isEmpty()) throw PlaylistEmptyException(tracker.failures)
        progress.update(DownloadPhase.UPLOADING)
        val byPosition = request.entries.associateBy { it.position }
        val tracks = successful.filter { it.state == PlaylistItemState.STAGED }.map { result ->
            val entry = byPosition.getValue(result.position)
            PlaylistTrack(entry.position, requireNotNull(result.fileId), entry.title, durationSeconds = entry.durationSeconds)
        }
        var remaining = tracks.size
        val receipt = try {
            PlaylistBatches(jobs, telegramFileSender).send(jobId, context, tracks) { remaining -= it }
            telegramFileSender.playlistReceipt(successful.size)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val retryable = PlaylistRetrySelection.entries(request.entries, tracker.failures).size
            throw PlaylistOperationException(DownloadFailureReason.DELIVERY_FAILED, error, remaining + retryable)
        }
        return tracker.summary(receipt)
    }

    private suspend fun processEntry(jobId: Long, entry: PlaylistAudioEntry, root: Path, request: PlaylistPlan, cached: String?): PlaylistAudioResult {
        if (cached != null) return save(jobId, PlaylistAudioResult(entry.position, cached))
        val directory = withContext(Dispatchers.IO) { Files.createDirectory(root.resolve(entry.position.toString())) }
        try {
            val file = try {
                entryDownloader.download(entry, directory, request.source)
            } catch (error: DownloadFailure) {
                if (!error.isPlaylistSourceFailure()) throw error
                logger.warn("PLAYLIST_JOB[{}] item {} failed: {}", jobId, entry.position, error.message, error)
                return save(jobId, error.itemFailure(entry.position))
            }
            val fileId = try {
                telegramFileSender.stagePlaylistAudio(file, entry)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw PlaylistOperationException(DownloadFailureReason.STORAGE_UNAVAILABLE, error)
            }
            return save(jobId, PlaylistAudioResult(entry.position, fileId))
        } finally {
            workDirCleaner.deleteRecursively(directory)
        }
    }

    private fun save(jobId: Long, result: PlaylistAudioResult): PlaylistAudioResult {
        if (!jobs.savePlaylistResult(jobId, result)) throw CancellationException("Playlist is no longer processing")
        return result
    }
}

/** A confirmed batch is checkpointed before another request can start. */
internal class PlaylistBatches(private val jobs: JobStore, private val delivery: PlaylistDelivery) {
    suspend fun send(jobId: Long, context: DeliveryContext.Chat, tracks: List<PlaylistTrack>, confirmed: (Int) -> Unit = {}): List<String> {
        return tracks.chunked(PlaylistTrack.MAX_BATCH_SIZE).flatMapIndexed { index, batch ->
            if (index > 0) delay(1000)
            currentCoroutineContext().ensureActive()
            val destination = if (index == 0) context else context.copy(replyToMessageId = null)
            val sent = delivery.sendAudioBatch(destination, batch)
            check(sent.size == batch.size) { "Incomplete playlist delivery" }
            val positions = batch.mapTo(mutableSetOf()) { it.position }
            val saved = retryJobDatabaseOperation { jobs.confirmPlaylistBatch(jobId, positions) }
            if (!saved) throw CancellationException("Playlist is no longer processing")
            confirmed(batch.size)
            sent
        }
    }
}
