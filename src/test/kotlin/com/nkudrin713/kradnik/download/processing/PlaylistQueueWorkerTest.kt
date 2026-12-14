package com.nkudrin713.kradnik.download.processing

import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.service.ActiveDownloadRegistry
import com.nkudrin713.kradnik.download.service.JobStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

class PlaylistQueueWorkerTest {
    @Test
    fun claimsAndProcessesOnlyPlaylistQueue() {
        val jobs = mockk<JobStore>()
        val processor = mockk<PlaylistJobProcessor>()
        val job = DownloadJob(recipient = JobRecipient(0, 0), id = 1, spec = testSpec())
        val processed = CountDownLatch(1)
        every { jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO) } returns job andThen null
        every { jobs.statusOf(1) } returns DownloadJobStatus.PROCESSING
        coEvery { processor.process(job) } coAnswers { processed.countDown() }
        val worker = PlaylistQueueWorker(
            jobs,
            processor,
            ActiveDownloadRegistry(),
            workers = 1,
            pollDelayMs = 1,
        )

        try {
            worker.start()
            assertTrue(processed.await(10, TimeUnit.SECONDS))
        } finally {
            worker.shutdown()
        }

        verify(atLeast = 1) { jobs.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO) }
        verify(exactly = 0) { jobs.claimNext(DownloadWorkloadType.SINGLE) }
    }
}
