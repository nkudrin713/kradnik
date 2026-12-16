package com.nkudrin713.kradnik.download.http

import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class HttpMediaDownloaderTest {
    @Test
    fun timesOutDuringTheBodyAndRemovesPartialFile(@TempDir directory: Path) = runTest {
        val finish = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/cover") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/jpeg")
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.write(1)
            exchange.responseBody.flush()
            finish.await(5, TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
        val output = directory.resolve("cover.jpg")
        try {
            val error = assertFailsWith<DownloadFailure> {
                HttpMediaDownloader().download(URI("http://127.0.0.1:${server.address.port}/cover"), "image/", 20L, Duration.ofMillis(500), followRedirects = true) { output }
            }
            assertEquals(DownloadFailureReason.SOURCE_TIMEOUT, error.reason)
            assertFalse(output.exists())
        } finally {
            finish.countDown()
            server.stop(0)
        }
    }

    @Test
    fun reportsTimeoutAsSourceFailureInsteadOfCancellingTheJob(@TempDir directory: Path) = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/slow") {
            Thread.sleep(150)
            it.close()
        }
        server.start()
        try {
            val error = assertFailsWith<DownloadFailure> {
                HttpMediaDownloader().download(URI("http://127.0.0.1:${server.address.port}/slow"), directory.resolve("photo.jpg"), "image/", 10_000_000L, Duration.ofMillis(50))
            }
            assertEquals(DownloadFailureReason.SOURCE_TIMEOUT, error.reason)
        } finally {
            server.stop(0)
        }
    }
}
