package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.admin.AdminRuntime
import com.nkudrin713.kradnik.download.cleanup.WorkDirCleaner
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.service.ActiveDownloadRegistry
import com.nkudrin713.kradnik.download.service.JobStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verifyOrder
import kotlinx.coroutines.awaitCancellation
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadQueueWorkerTest {
    private val jobs = mockk<JobStore>(relaxed = true)
    private val processor = mockk<DownloadJobProcessor>()
    private val playlistProcessor = mockk<PlaylistJobProcessor>()
    private val cleaner = mockk<WorkDirCleaner>(relaxed = true)
    private val activeDownloads = ActiveDownloadRegistry()
    private val runtime = AdminRuntime(true)

    init {
        every { jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO) } returns null
    }

    @Test
    fun threeJobsRunTogetherAndRemainingJobsStayInDatabaseUntilCapacityIsFree() {
        val queue = ConcurrentLinkedQueue((1L..100L).map { DownloadJob(recipient = JobRecipient(0, 0), id = it, spec = testSpec()) })
        val started = CountDownLatch(3)
        val fourth = CountDownLatch(1)
        val finish = Semaphore(0)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val claimed = AtomicInteger()
        val seen = ConcurrentHashMap.newKeySet<Long>()
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } answers {
            claimed.incrementAndGet()
            queue.poll()
        }
        every { jobs.statusOf(any()) } returns DownloadJobStatus.PROCESSING
        coEvery { processor.process(any()) } coAnswers {
            val job = firstArg<DownloadJob>()
            assertTrue(seen.add(job.id))
            val current = active.incrementAndGet()
            maximum.accumulateAndGet(current, ::maxOf)
            started.countDown()
            if (seen.size >= 4) fourth.countDown()
            try {
                finish.acquire()
            } finally {
                active.decrementAndGet()
            }
        }
        val worker = DownloadQueueWorker(jobs, processor, playlistProcessor, activeDownloads, cleaner, playlistWorkers = 1, workers = 3, pollDelayMs = 1, runtime = runtime)
        try {
            worker.start()
            assertTrue(started.await(10, TimeUnit.SECONDS))
            assertEquals(3, active.get())
            assertEquals(3, runtime.snapshot().workers.count { it.state == "BUSY" })
            assertEquals(3, claimed.get())
            assertEquals(97, queue.size)
            finish.release()
            assertTrue(fourth.await(10, TimeUnit.SECONDS))
            assertEquals(96, queue.size)
            assertEquals(3, maximum.get())
        } finally {
            worker.shutdown()
        }
        assertEquals(0, active.get())
        assertTrue(runtime.snapshot().workers.all { it.state == "STOPPED" && it.jobId == null })
        verifyOrder {
            cleaner.cleanInterruptedJobs()
            jobs.requeueProcessingJobs()
            jobs.claimNext(DownloadWorkloadType.SINGLE)
        }
    }

    @Test
    fun failedIterationDoesNotKillWorkerAndStartupRecoveryRunsFirst() {
        val calls = AtomicInteger()
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } answers {
            when (calls.incrementAndGet()) {
                1 -> throw IllegalStateException("database temporarily unavailable")
                2 -> DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec())
                3 -> DownloadJob(recipient = JobRecipient(0, 0), id = 2, spec = testSpec())
                else -> null
            }
        }
        every { jobs.statusOf(any()) } returns DownloadJobStatus.PROCESSING
        val processed = CountDownLatch(1)
        coEvery { processor.process(match { it.id == 1L }) } throws IllegalStateException("unexpected failure")
        coEvery { processor.process(match { it.id == 2L }) } coAnswers { processed.countDown() }
        val worker = DownloadQueueWorker(jobs, processor, playlistProcessor, activeDownloads, cleaner, playlistWorkers = 1, workers = 1, pollDelayMs = 1, runtime = runtime)
        try {
            worker.start()
            assertTrue(processed.await(10, TimeUnit.SECONDS))
        } finally {
            worker.shutdown()
        }
        assertEquals(2L, runtime.snapshot().errors.first().counts["WORKER"])
        assertTrue(runtime.snapshot().workers.all { it.state == "STOPPED" })
    }

    @Test
    fun cancellationAfterClaimPreventsProcessing() {
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } returns DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec()) andThen null
        val checked = CountDownLatch(1)
        every { jobs.statusOf(1) } answers {
            checked.countDown()
            DownloadJobStatus.CANCELLED_BY_USER
        }
        val worker = DownloadQueueWorker(jobs, processor, playlistProcessor, activeDownloads, cleaner, playlistWorkers = 1, workers = 1, pollDelayMs = 1)
        try {
            worker.start()
            assertTrue(checked.await(10, TimeUnit.SECONDS))
        } finally {
            worker.shutdown()
        }
        coVerify(exactly = 0) { processor.process(any()) }
        assertFalse(activeDownloads.cancel(1))
    }

    @Test
    fun shutdownCancelsActiveCoroutineAndRemovesItsRegistration() {
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } returns DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec()) andThen null
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        coEvery { processor.process(any()) } coAnswers {
            started.countDown()
            try {
                awaitCancellation()
            } finally {
                stopped.countDown()
            }
        }
        val worker = DownloadQueueWorker(jobs, processor, playlistProcessor, activeDownloads, cleaner, playlistWorkers = 1, workers = 1, pollDelayMs = 1, runtime = runtime)
        try {
            worker.start()
            assertTrue(started.await(10, TimeUnit.SECONDS))
        } finally {
            worker.shutdown()
        }
        assertEquals(0, stopped.count)
        assertFalse(activeDownloads.cancel(1))
        assertTrue(runtime.snapshot().workers.all { it.state == "STOPPED" && it.jobId == null })
    }
}
