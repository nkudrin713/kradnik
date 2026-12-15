package com.nkudrin713.kradnik.download.service

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.testSpec
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertIs

class DownloadCancellationServiceTest {
    private val jobs = mockk<JobStore>()
    private val activeDownloads = mockk<ActiveDownloadRegistry>()
    private val service = DownloadCancellationService(jobs, activeDownloads)

    @Test
    fun cancelsOwnedJobAndSignalsActiveWorker() {
        val job = job()
        every { jobs.findById(1) } returns job
        every { jobs.cancelByUser(1, 10) } returns true
        every { activeDownloads.cancel(1) } returns true

        val result = service.cancel(1, 10, MessageAddress.Chat(20, 30))

        assertIs<DownloadCancellation.Cancelled>(result)
        verify { jobs.cancelByUser(1, 10) }
        verify { activeDownloads.cancel(1) }
    }

    @Test
    fun doesNotCancelAnotherUsersJob() {
        every { jobs.findById(1) } returns job()

        val result = service.cancel(1, 99, MessageAddress.Chat(20, 30))

        assertIs<DownloadCancellation.NotOwner>(result)
        verify(exactly = 0) { jobs.cancelByUser(any(), any()) }
        verify(exactly = 0) { activeDownloads.cancel(any()) }
    }

    @Test
    fun returnsCancelledJobForBackToOptions() {
        val job = job(DownloadJobStatus.CANCELLED_BY_USER)
        every { jobs.findById(1) } returns job

        val result = service.cancelledJob(1, 10, MessageAddress.Chat(20, 30))

        assertIs<DownloadJob>(result)
    }

    private fun job(status: DownloadJobStatus = DownloadJobStatus.QUEUED) = DownloadJob(status = status, recipient = JobRecipient(10, 20), statusAddress = MessageAddress.Chat(20, 30), id = 1, spec = testSpec())
}
