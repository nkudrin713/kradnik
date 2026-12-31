package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.postgresql.util.PSQLException
import org.springframework.dao.DataIntegrityViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class JobStoreTest {
    private val repository = mockk<DownloadJobRepository>()
    private val cache = JobStore(repository)

    private fun conflict(constraint: String): DataIntegrityViolationException {
        val cause = mockk<PSQLException>()
        every { cause.cause } returns null
        every { cause.sqlState } returns "23505"
        every { cause.serverErrorMessage?.constraint } returns constraint
        return DataIntegrityViolationException("conflict", cause)
    }

    @Test
    fun boundedClaimConflictsYieldToTheNextWakeup() {
        val failure = conflict("uq_processing_user")
        every { repository.tryClaim(any(), any(), any(), any()) } throws failure
        assertNull(cache.claimNext(DownloadWorkloadType.SINGLE))
        verify(exactly = 3) { repository.tryClaim(any(), any(), any(), any()) }
    }

    @Test
    fun unexpectedConstraintsAreNotRetried() {
        val failure = conflict("idx_download_jobs_telegram_update_id")
        every { repository.tryClaim(any(), any(), any(), any()) } throws failure
        assertFailsWith<DataIntegrityViolationException> { cache.claimNext(DownloadWorkloadType.SINGLE) }
        verify(exactly = 1) { repository.tryClaim(any(), any(), any(), any()) }
    }

    @Test
    fun cacheReadsTheSavedIdentityAndReturnsTheReceiptVerbatim() {
        val receipt = "post:v2:{\"text\":\"Saved text\",\"items\":[]}"
        every { repository.findCachedReceipt("unchanged", "youtube", "video", "") } returns receipt

        assertEquals(receipt, cache.find(testSpec().copy(cacheKey = "unchanged")))

        verify(exactly = 1) { repository.findCachedReceipt("unchanged", "youtube", "video", "") }
    }

    @Test
    fun playlistCacheUsesTheSavedEncodingWithoutRebuildingSourceSettings() {
        val source = SourceRequest(
            SourceRef(DownloadPlatform.YOUTUBE, "url", "normalized"),
            "saved-preset",
            ExtractorSettings("saved-format", listOf("--saved-arg", "value")),
        )
        val keys = mapOf("entry" to "key")
        every { repository.findAudioFiles("youtube", setOf("key")) } returns emptyList()
        every { repository.findPlaylistFiles("youtube", arrayOf("entry"), "saved-preset", "saved-format", "[\"--saved-arg\",\"value\"]") } returns emptyList()

        assertEquals(emptyMap(), cache.findAudio(emptyMap(), source))
        assertEquals(emptyMap(), cache.findAudio(keys, source.copy(extractor = null)))
        assertEquals(emptyMap(), cache.findAudio(keys, source.copy(extractor = ExtractorSettings(" "))))
        assertEquals(emptyMap(), cache.findAudio(keys, source))

        verify(exactly = 3) { repository.findAudioFiles(any(), any()) }
        verify(exactly = 1) { repository.findPlaylistFiles(any(), any(), any(), any(), any()) }
    }
}
