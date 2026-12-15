package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.delivery.PlaylistDeliveryResult
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistItemState
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.progress.PlaylistProgress

/** Owned by one attempt; serialized updates cannot publish an older count after a newer one. */
class PlaylistProgressTracker(
    private val entries: List<PlaylistAudioEntry>,
    private val progress: JobProgress,
    completed: List<PlaylistAudioResult> = emptyList(),
) {
    private val active = linkedMapOf<Int, PlaylistAudioEntry>()
    private val recorded = completed.associateBy { it.position }
    val pending = entries.filterNot { it.position in recorded }
    private val restored = entries.mapNotNull { recorded[it.position] }
    val ready = restored.filter { it.state != PlaylistItemState.FAILED }
    private val failed = restored.filterTo(mutableListOf()) { it.state == PlaylistItemState.FAILED }
    private var successful = ready.size
    val failures: List<PlaylistAudioResult> get() = failed.sortedBy { it.position }
    private var warned = false

    @Synchronized
    fun downloading(downloads: List<PlaylistAudioEntry>) {
        if (warned) return
        if (downloads.size < 20 && downloads.sumOf { (it.durationSeconds ?: 0).toLong() } < 3600) return
        warned = true
        emit(longWait = true)
    }

    @Synchronized
    fun started(entry: PlaylistAudioEntry) {
        active[entry.position] = entry
        emit()
    }

    @Synchronized
    fun finished(entry: PlaylistAudioEntry, failure: PlaylistAudioResult? = null) {
        active.remove(entry.position)
        if (failure == null) successful++ else failed += failure
        emit()
    }

    /** Read only after all item workers have joined. */
    fun summary(receipt: String) = PlaylistDeliveryResult(successful, failed.size, receipt, failures)

    private fun emit(longWait: Boolean = false) {
        progress.playlist(PlaylistProgress(entries.size, successful, failed.size, active.values.sortedBy { it.position }, longWait))
    }
}
