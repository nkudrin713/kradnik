package com.nkudrin713.kradnik.download.repository

import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals

class JpaJobStoreTest {
    private val repository = mockk<DownloadJobRepository>()
    private val cache = JpaJobStore(repository)

    @Test
    fun cacheReadsTheSavedIdentityAndReturnsTheReceiptVerbatim() {
        val receipt = "post:v2:{\"text\":\"Saved text\",\"items\":[]}"
        every { repository.findCachedCompletedJob("unchanged", "youtube", "video", "") } returns DownloadJobEntity(telegramFileId = receipt)

        assertEquals(receipt, cache.find(testSpec().copy(cacheKey = "unchanged")))

        verify(exactly = 1) { repository.findCachedCompletedJob("unchanged", "youtube", "video", "") }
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
        every { repository.findPlaylistFiles("youtube", setOf("entry"), "saved-preset", "saved-format", "[\"--saved-arg\",\"value\"]") } returns emptyList()

        assertEquals(emptyMap(), cache.findAudio(emptyMap(), source))
        assertEquals(emptyMap(), cache.findAudio(keys, source.copy(extractor = null)))
        assertEquals(emptyMap(), cache.findAudio(keys, source.copy(extractor = ExtractorSettings(" "))))
        assertEquals(emptyMap(), cache.findAudio(keys, source))

        verify(exactly = 3) { repository.findAudioFiles(any(), any()) }
        verify(exactly = 1) { repository.findPlaylistFiles(any(), any(), any(), any(), any()) }
    }
}
