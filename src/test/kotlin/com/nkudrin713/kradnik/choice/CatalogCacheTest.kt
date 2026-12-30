package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class CatalogCacheTest {
    private val request = SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "short", "canonical"), "preset")
    private val catalog = object : PreparedSource {
        override val metadata = MediaMetadata(title = "Example")
    }

    @Test
    fun concurrentRequestsShareOneLoadAndWaiterCancellationIsLocal() = runTest {
        var now = 0L
        val cache = CatalogCache { now }
        val gate = CompletableDeferred<Unit>()
        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            cache.get(request) {
                gate.await()
                catalog
            }
        }
        val others = List(2) {
            async(start = CoroutineStart.UNDISPATCHED) { cache.get(request) { error("duplicate") } }
        }
        others.first().cancelAndJoin()
        gate.complete(Unit)
        val result = owner.await()
        assertSame(result, others.last().await())
        val alias = request.copy(ref = request.ref.copy(originalUrl = "canonical"))
        assertSame(result, cache.get(alias) { error("miss") })
        now = Duration.ofMinutes(5).toNanos()
        assertFailsWith<IllegalStateException> { cache.get(request) { error("expired") } }
        assertEquals(catalog.metadata, cache.get(request) { catalog }.metadata)
    }

    @Test
    fun keysIncludeSettingsAndCacheIsBounded() = runTest {
        val cache = CatalogCache()
        repeat(257) { cache.get(request.copy(presetName = it.toString())) { catalog } }
        assertFailsWith<IllegalStateException> { cache.get(request.copy(presetName = "0")) { error("evicted") } }
        cache.get(request.copy(presetName = "1")) { error("unexpected miss") }
    }
}
