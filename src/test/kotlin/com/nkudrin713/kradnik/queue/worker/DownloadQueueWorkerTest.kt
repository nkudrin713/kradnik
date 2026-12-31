package com.nkudrin713.kradnik.queue.worker

import com.nkudrin713.kradnik.admin.AdminRuntime
import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.queue.ActiveDownloadRegistry
import com.nkudrin713.kradnik.queue.ClaimedJob
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
import io.mockk.coEvery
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
    private val processor = mockk<JobExecutor>()
    private val cleaner = mockk<WorkDirCleaner>(relaxed = true)
    private val activeDownloads = ActiveDownloadRegistry()
    private val runtime = AdminRuntime(true)

    init {
        every { jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO) } returns null
    }

    @Test
    fun idleSlotsDoNotIndependentlyPollOrFanOutOneSignal() {
        val checks = java.util.concurrent.LinkedBlockingQueue<DownloadWorkloadType>()
        every { jobs.claimNext(any()) } answers {
            checks.add(firstArg())
            null
        }
        val worker = DownloadQueueWorker(jobs, processor, activeDownloads, cleaner, workers = 8, playlistWorkers = 4, pollDelayMs = 10)
        try {
            worker.start()
            assertEquals(DownloadWorkloadType.entries.toSet(), List(2) { checks.poll(5, TimeUnit.SECONDS) }.toSet())
            assertEquals(null, checks.poll(150, TimeUnit.MILLISECONDS))
            worker.signal(DownloadWorkloadType.SINGLE.dbValue)
            assertEquals(DownloadWorkloadType.SINGLE, checks.poll(5, TimeUnit.SECONDS))
            assertEquals(null, checks.poll(150, TimeUnit.MILLISECONDS))
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun lastJobDoesNotWakeAnotherSlotOrRefillOnCompletion() {
        val job = DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec())
        val processed = CountDownLatch(1)
        val extra = CountDownLatch(1)
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } returns ClaimedJob(job, hasMore = false) andThenAnswer {
            extra.countDown()
            null
        }
        coEvery { processor.process(job) } coAnswers { processed.countDown() }
        val worker = DownloadQueueWorker(jobs, processor, activeDownloads, cleaner, workers = 2, playlistWorkers = 0)
        try {
            worker.start()
            assertTrue(processed.await(5, TimeUnit.SECONDS))
            assertFalse(extra.await(200, TimeUnit.MILLISECONDS))
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun completionRetriesSignalConsumedByAnotherSlotDuringProcessing() {
        val first = DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec())
        val started = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val processed = CountDownLatch(1)
        val calls = AtomicInteger()
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } answers {
            when (calls.incrementAndGet()) {
                1 -> ClaimedJob(first, hasMore = false)

                2 -> {
                    blocked.countDown()
                    null
                }

                3 -> ClaimedJob(DownloadJob(first.spec, 2, first.recipient), hasMore = false)

                else -> null
            }
        }
        coEvery { processor.process(any()) } coAnswers {
            if (firstArg<DownloadJob>().id == 1L) {
                started.countDown()
                finish.await()
            } else {
                processed.countDown()
            }
        }
        val worker = DownloadQueueWorker(jobs, processor, activeDownloads, cleaner, workers = 2, playlistWorkers = 0)
        try {
            worker.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            worker.signal(DownloadWorkloadType.SINGLE.dbValue)
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            finish.countDown()
            assertTrue(processed.await(5, TimeUnit.SECONDS))
        } finally {
            finish.countDown()
            worker.shutdown()
        }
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
            queue.poll()?.let { ClaimedJob(it, hasMore = queue.isNotEmpty()) }
        }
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
        val worker = DownloadQueueWorker(jobs, processor, activeDownloads, cleaner, playlistWorkers = 1, workers = 3, pollDelayMs = 1, runtime = runtime)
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
            jobs.recoverExpired()
            jobs.claimNext(DownloadWorkloadType.SINGLE)
        }
    }

    @Test
    fun failedIterationDoesNotKillWorkerAndStartupRecoveryRunsFirst() {
        val calls = AtomicInteger()
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } answers {
            when (calls.incrementAndGet()) {
                1 -> throw IllegalStateException("database temporarily unavailable")
                2 -> ClaimedJob(DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec()), hasMore = true)
                3 -> ClaimedJob(DownloadJob(recipient = JobRecipient(0, 0), id = 2, spec = testSpec()), hasMore = false)
                else -> null
            }
        }
        val processed = CountDownLatch(1)
        coEvery { processor.process(match { it.id == 1L }) } throws IllegalStateException("unexpected failure")
        coEvery { processor.process(match { it.id == 2L }) } coAnswers { processed.countDown() }
        val worker = DownloadQueueWorker(jobs, processor, activeDownloads, cleaner, playlistWorkers = 1, workers = 1, pollDelayMs = 1, runtime = runtime)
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
    fun shutdownCancelsActiveCoroutineAndRemovesItsRegistration() {
        val job = DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec())
        every { jobs.claimNext(DownloadWorkloadType.SINGLE) } returns ClaimedJob(job, hasMore = false) andThen null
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
        val worker = DownloadQueueWorker(jobs, processor, activeDownloads, cleaner, playlistWorkers = 1, workers = 1, pollDelayMs = 1, runtime = runtime)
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
