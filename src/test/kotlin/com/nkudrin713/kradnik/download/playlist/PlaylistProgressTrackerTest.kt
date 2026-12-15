package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistItemFailure
import com.nkudrin713.kradnik.download.progress.DownloadPhase
import com.nkudrin713.kradnik.download.progress.JobProgress
import com.nkudrin713.kradnik.download.progress.PlaylistProgress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PlaylistProgressTrackerTest {
    @Test
    fun restoresByPositionEvenWhenTracksRepeatAndResultsArriveOutOfOrder() {
        val entries = listOf(3, 8, 12).map { PlaylistAudioEntry(it, "same", "url", "Track", null) }
        val saved = listOf(PlaylistAudioResult(12, "last"), PlaylistAudioResult(3, error = "missing"))
        val tracker = PlaylistProgressTracker(entries, JobProgress {}, saved)
        assertEquals(listOf(entries[1]), tracker.pending)
        assertEquals(listOf(saved.first()), tracker.ready)
        tracker.finished(entries[1])
        val summary = tracker.summary("receipt")
        assertEquals(2, summary.successfulCount)
        assertEquals(1, summary.failures.size)
        assertEquals(listOf(saved.last()), summary.failures)
    }

    @Test
    fun resumesCountsTracksBothActiveEntriesAndWarnsOnlyOnceForActualDownloads() {
        val events = mutableListOf<PlaylistProgress>()
        val progress = object : JobProgress {
            override fun update(phase: DownloadPhase) {}
            override fun playlist(progress: PlaylistProgress) {
                events += progress
            }
        }
        val entries = (1..3).map { PlaylistAudioEntry(it, "$it", "url", "Title $it", 4000) }
        val tracker = PlaylistProgressTracker(entries, progress, listOf(PlaylistAudioResult(1, failure = PlaylistItemFailure.UNAVAILABLE)))
        tracker.started(entries[1])
        tracker.started(entries[2])
        tracker.downloading(tracker.pending)
        tracker.downloading(tracker.pending)
        assertEquals(1, events.count { it.longWait })
        assertEquals(listOf(2, 3), events.last().active.map { it.position })
        tracker.finished(entries[2])
        assertEquals(1, events.last().successful)
        assertEquals(1, events.last().failed)
        assertEquals(listOf(2), events.last().active.map { it.position })
        events.clear()
        val cached = PlaylistProgressTracker(entries, progress)
        cached.started(entries[0])
        cached.downloading(emptyList())
        assertFalse(events.any { it.longWait })
    }
}
