package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.queue.worker.DownloadQueueWorker
import com.nkudrin713.kradnik.queue.worker.JobExecutor
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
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
        every { jobs.recoverExpired() } throws IllegalStateException("database unavailable")
        val worker = DownloadQueueWorker(jobs, mockk(), ActiveDownloadRegistry(), mockk(relaxed = true), workers = 1, playlistWorkers = 1)
        try {
            assertFailsWith<IllegalStateException> { worker.start() }
        } finally {
            worker.shutdown()
        }
        verify(exactly = 0) { jobs.claimNext(any()) }
    }

    @Test
    fun recoversOnceBeforeBothPoolsAndForwardsTheClaimedPlaylist() {
        val jobs = mockk<JobStore>()
        val cleaner = mockk<WorkDirCleaner>(relaxed = true)
        val executor = mockk<JobExecutor>()
        val job = DownloadJob(recipient = JobRecipient(1, 2), id = 1, spec = PlaylistPlan(testSpec().source, "playlist", emptyList()))
        val processed = CountDownLatch(1)
        val polled = CountDownLatch(1)
        every { jobs.recoverExpired() } returns 1
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } answers {
            polled.countDown()
            null
        }
        every { jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO) } returns ClaimedJob(job, hasMore = false) andThen null
        coEvery { executor.process(job) } coAnswers { processed.countDown() }
        val worker = DownloadQueueWorker(jobs, executor, ActiveDownloadRegistry(), cleaner, workers = 1, playlistWorkers = 1, pollDelayMs = 1)
        try {
            worker.start()
            assertTrue(polled.await(10, TimeUnit.SECONDS))
            assertTrue(processed.await(10, TimeUnit.SECONDS))
        } finally {
            worker.shutdown()
        }

        verify(exactly = 1) { cleaner.cleanInterruptedJobs() }
        verify(exactly = 1) { jobs.recoverExpired() }
        verifyOrder {
            cleaner.cleanInterruptedJobs()
            jobs.recoverExpired()
            jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO)
        }
        coVerify(exactly = 1) { executor.process(job) }
    }
}
