package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.service.ActiveDownloadRegistry
import com.nkudrin713.kradnik.download.service.JobStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlaylistQueueWorkerTest {
    @Test
    fun recoveryFailurePreventsBothPoolsFromClaimingJobs() {
        val jobs = mockk<JobStore>()
        every { jobs.requeueProcessingJobs() } throws IllegalStateException("database unavailable")
        val worker = DownloadQueueWorker(jobs, mockk(), mockk(), ActiveDownloadRegistry(), mockk(relaxed = true), workers = 1, playlistWorkers = 1)
        try {
            assertFailsWith<IllegalStateException> { worker.start() }
        } finally {
            worker.shutdown()
        }
        verify(exactly = 0) { jobs.claimNext(any()) }
    }

    @Test
    fun recoversOnceBeforeBothPoolsAndRoutesPlaylistsToTheirOwnProcessor() {
        val jobs = mockk<JobStore>()
        val cleaner = mockk<WorkDirCleaner>(relaxed = true)
        val singles = mockk<DownloadJobProcessor>()
        val playlists = mockk<PlaylistJobProcessor>()
        val job = DownloadJob(recipient = JobRecipient(1, 2), id = 1, spec = PlaylistPlan(testSpec().source, "playlist", emptyList()))
        val processed = CountDownLatch(1)
        val polled = CountDownLatch(1)
        every { jobs.requeueProcessingJobs() } returns 1
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } answers {
            polled.countDown()
            null
        }
        every { jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO) } returns job andThen null
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        coEvery { playlists.process(job) } coAnswers { processed.countDown() }
        val worker = DownloadQueueWorker(jobs, singles, playlists, ActiveDownloadRegistry(), cleaner, workers = 1, playlistWorkers = 1, pollDelayMs = 1)
        try {
            worker.start()
            assertTrue(polled.await(10, TimeUnit.SECONDS))
            assertTrue(processed.await(10, TimeUnit.SECONDS))
        } finally {
            worker.shutdown()
        }

        verify(exactly = 1) { cleaner.cleanInterruptedJobs() }
        verify(exactly = 1) { jobs.requeueProcessingJobs() }
        verifyOrder {
            cleaner.cleanInterruptedJobs()
            jobs.requeueProcessingJobs()
            jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO)
        }
        coVerify(exactly = 0) { singles.process(any()) }
        coVerify(exactly = 1) { playlists.process(job) }
    }
}
