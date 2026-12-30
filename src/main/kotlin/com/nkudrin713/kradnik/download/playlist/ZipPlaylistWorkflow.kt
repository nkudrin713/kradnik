package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.AudioDownloader
import com.nkudrin713.kradnik.download.DeliveryResult
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadPhase
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.PlaylistSizeLimitException
import com.nkudrin713.kradnik.download.PlaylistWorkspaceBudget
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.download.monitorWorkspace
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobClaim
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.telegram.sender.DeliveryContext
import com.nkudrin713.kradnik.telegram.sender.TelegramPlaylistSender
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

@Component
class ZipPlaylistWorkflow(
    private val jobs: JobStore,
    private val entryDownloader: AudioDownloader,
    private val zipBuilder: PlaylistZipBuilder,
    private val telegramMediaSender: TelegramPlaylistSender,
    private val uploadLimits: TelegramUploadLimits,
    private val workDirCleaner: WorkDirCleaner,
    private val budget: PlaylistWorkspaceBudget,
    @Value($$"${download.playlist-zip-timeout:2h}") private val timeout: Duration = Duration.ofHours(2),
    private val items: PlaylistItems = PlaylistItems(),
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        require(timeout.isPositive) { "download.playlist-zip-timeout must be positive" }
    }

    /**
     * Downloads entries, builds a ZIP, and sends it under one timeout with periodic workspace-budget checks.
     * Retries rebuild all local files. Recognized source failures skip individual entries; size-limit and
     * other failures abort the attempt. Both downloaded files and the final archive must fit the upload limit.
     *
     * Returns null when a job-state check before packing or sending finds the job is no longer processing.
     * An empty result fails the attempt. The workflow timeout becomes an [IllegalStateException], while
     * parent cancellation propagates. The caller owns cleanup of [root], including partial files and the ZIP.
     */
    suspend fun run(claim: JobClaim, request: PlaylistPlan, context: DeliveryContext.Chat, root: Path, progress: JobProgress): DeliveryResult.Playlist? {
        try {
            return withTimeout(timeout.toMillis().milliseconds) {
                monitorWorkspace({ budget.check(root) }) {
                    downloadAndSend(claim, request, context, root, progress)
                }
            }
        } catch (error: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Playlist archive exceeded its time limit", error)
        }
    }

    private suspend fun downloadAndSend(claim: JobClaim, request: PlaylistPlan, context: DeliveryContext.Chat, root: Path, progress: JobProgress): DeliveryResult.Playlist? {
        val totalBytes = AtomicLong()
        val tracker = PlaylistProgressTracker(request.entries, progress)
        // Local results belong to this attempt. Startup cleanup removes all files, so retries rebuild the archive.
        val files = items.map(claim.id, tracker.pending) { entry ->
            tracker.started(entry)
            tracker.downloading(tracker.pending)
            val directory = withContext(Dispatchers.IO) { Files.createDirectory(root.resolve(entry.position.toString())) }
            val file = try {
                entryDownloader.download(entry, directory, request.source)
            } catch (error: DownloadFailure) {
                if (error.reason == DownloadFailureReason.TOO_LARGE) throw PlaylistSizeLimitException(error)
                if (!error.isPlaylistSourceFailure()) throw error
                budget.check(root)
                logger.warn("PLAYLIST_JOB[{}] item {} unavailable: {}", claim.id, entry.position, error.message, error)
                tracker.finished(entry, error.itemFailure(entry.position))
                workDirCleaner.deleteRecursively(directory)
                return@map null
            }
            val size = withContext(Dispatchers.IO) { Files.size(file.file) }
            if (totalBytes.addAndGet(size) > uploadLimits.maxUploadBytes) throw PlaylistSizeLimitException()
            tracker.finished(entry)
            PlaylistLocalFile(entry, file.file)
        }
        val saved = withContext(Dispatchers.IO) {
            jobs.statusOf(claim.id) == DownloadJobStatus.PROCESSING && jobs.savePlaylistFailures(claim, tracker.failures)
        }
        if (!saved) return null
        if (files.isEmpty()) throw PlaylistEmptyException(tracker.failures)
        progress.update(DownloadPhase.PACKING)
        val archive = try {
            zipBuilder.build(files, request.title, root, uploadLimits.maxUploadBytes)
        } catch (error: CancellationException) {
            throw error
        } catch (error: PlaylistSizeLimitException) {
            throw error
        } catch (error: Exception) {
            throw PlaylistOperationException(DownloadFailureReason.ARCHIVE_FAILED, error)
        }
        if (withContext(Dispatchers.IO) { jobs.statusOf(claim.id) } != DownloadJobStatus.PROCESSING) return null
        currentCoroutineContext().ensureActive()
        progress.update(DownloadPhase.UPLOADING)
        val fileId = try {
            telegramMediaSender.sendArchive(context, archive)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw PlaylistOperationException(DownloadFailureReason.DELIVERY_FAILED, error)
        }
        return tracker.summary(fileId)
    }
}
