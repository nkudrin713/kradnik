package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.AudioDownloader
import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadPhase
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistItemState
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.retryableEntries
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobClaim
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.queue.retryJobDatabaseOperation
import com.nkudrin713.kradnik.telegram.PlaylistTrack
import com.nkudrin713.kradnik.telegram.StorageRequest
import com.nkudrin713.kradnik.telegram.sender.DeliveryContext
import com.nkudrin713.kradnik.telegram.sender.TelegramPlaylistSender
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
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
import kotlin.time.Duration.Companion.seconds

@Component
class AudioMessagesPlaylistWorkflow(
    private val jobs: JobStore,
    private val entryDownloader: AudioDownloader,
    private val telegramFileSender: TelegramPlaylistSender,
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
    suspend fun run(claim: JobClaim, request: PlaylistPlan, completedEntries: List<PlaylistAudioResult>, context: DeliveryContext.Chat, root: Path, progress: JobProgress): DeliveryResult.Playlist? {
        val tracker = PlaylistProgressTracker(request.entries, progress, completedEntries)
        val pending = tracker.pending
        val keys = pending.associate { it.sourceId to entryDownloader.cacheKey(it, request.source) }
        val cached = withContext(Dispatchers.IO) { jobs.findAudio(keys, request.source) }
        val missing = pending.filterNot { it.sourceId in cached }
        if (missing.isNotEmpty()) {
            try {
                kotlinx.coroutines.withContext(StorageRequest) { telegramFileSender.checkStorage() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw PlaylistOperationException(DownloadFailureReason.STORAGE_UNAVAILABLE, error)
            }
        }
        val staged = items.map(claim.id, pending) { entry ->
            tracker.started(entry)
            val cachedId = cached[entry.sourceId]
            if (cachedId == null) tracker.downloading(missing)
            val result = processEntry(claim, entry, root, request, cachedId)
            val failure = result.takeIf { it.state == PlaylistItemState.FAILED }
            tracker.finished(entry, failure)
            result.takeIf { failure == null }
        }
        if (withContext(Dispatchers.IO) { jobs.statusOf(claim.id) } != DownloadJobStatus.PROCESSING) return null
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
            PlaylistBatches(jobs, telegramFileSender).send(claim, context, tracks) { remaining -= it }
            telegramFileSender.playlistReceipt(successful.size)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val retryable = request.entries.retryableEntries(tracker.failures).size
            throw PlaylistOperationException(DownloadFailureReason.DELIVERY_FAILED, error, remaining + retryable)
        }
        return tracker.summary(receipt)
    }

    private suspend fun processEntry(claim: JobClaim, entry: PlaylistAudioEntry, root: Path, request: PlaylistPlan, cached: String?): PlaylistAudioResult {
        if (cached != null) return save(claim, PlaylistAudioResult(entry.position, cached))
        val directory = withContext(Dispatchers.IO) { Files.createDirectory(root.resolve(entry.position.toString())) }
        try {
            val file = try {
                entryDownloader.download(entry, directory, request.source)
            } catch (error: DownloadFailure) {
                if (!error.isPlaylistSourceFailure()) throw error
                logger.warn("PLAYLIST_JOB[{}] item {} failed: {}", claim.id, entry.position, error.message, error)
                return save(claim, error.itemFailure(entry.position))
            }
            val fileId = try {
                kotlinx.coroutines.withContext(StorageRequest) { telegramFileSender.stagePlaylistAudio(file, entry) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw PlaylistOperationException(DownloadFailureReason.STORAGE_UNAVAILABLE, error)
            }
            return save(claim, PlaylistAudioResult(entry.position, fileId))
        } finally {
            workDirCleaner.deleteRecursively(directory)
        }
    }

    private fun save(claim: JobClaim, result: PlaylistAudioResult): PlaylistAudioResult {
        if (!jobs.savePlaylistResult(claim, result)) throw CancellationException("Playlist is no longer processing")
        return result
    }
}

/** A confirmed batch is checkpointed before another request can start. */
internal class PlaylistBatches(private val jobs: JobStore, private val delivery: TelegramPlaylistSender) {
    suspend fun send(claim: JobClaim, context: DeliveryContext.Chat, tracks: List<PlaylistTrack>, confirmed: (Int) -> Unit = {}) {
        tracks.chunked(PlaylistTrack.MAX_BATCH_SIZE).forEachIndexed { index, batch ->
            if (index > 0) delay(1.seconds)
            currentCoroutineContext().ensureActive()
            val destination = if (index == 0) context else context.copy(replyToMessageId = null)
            val sent = delivery.sendAudioBatch(destination, batch)
            check(sent.size == batch.size) { "Incomplete playlist delivery" }
            val positions = batch.mapTo(mutableSetOf()) { it.position }
            val saved = retryJobDatabaseOperation { jobs.confirmPlaylistBatch(claim, positions) }
            if (!saved) throw CancellationException("Playlist is no longer processing")
            confirmed(batch.size)
        }
    }
}
