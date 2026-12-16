package com.nkudrin713.kradnik.download.cover

import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.http.HttpMediaDownloader
import com.nkudrin713.kradnik.download.http.MediaHttpException
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Path
import java.time.Duration

/**
 * Downloads the thumbnail selected by [SourceRegistry][com.nkudrin713.kradnik.download.SourceRegistry].
 * It accepts known image content types, enforces [TelegramUploadLimits] against both headers and streamed bytes,
 * and removes a partial output before propagating a failure.
 */
@Component
class CoverDownloader(
    uploadLimits: TelegramUploadLimits,
    private val media: HttpMediaDownloader = HttpMediaDownloader(),
) {
    private val maxCoverBytes = uploadLimits.maxCoverBytes

    suspend fun download(url: String, outputDir: Path): DownloadedFile {
        val uri = runCatching { URI.create(url) }
            .getOrElse { throw CoverDownloadException("Cover URL is invalid") }
        if (uri.scheme != "https" && uri.scheme != "http") {
            throw CoverDownloadException("Cover URL scheme is not supported")
        }
        return try {
            media.download(uri, "image/", maxCoverBytes, REQUEST_TIMEOUT, followRedirects = true) { contentType ->
                val extension = EXTENSIONS[contentType] ?: throw CoverDownloadException("Cover response is not a supported image")
                outputDir.resolve("cover.$extension")
            }
        } catch (error: DownloadRejectedException) {
            throw CoverTooLargeException()
        } catch (error: MediaHttpException) {
            throw CoverDownloadException("Cover request failed: status=${error.statusCode}")
        } catch (error: DownloadFailure) {
            if (error is CoverDownloadException) throw error
            throw CoverDownloadException(error.message ?: "Cover request failed", error.reason)
        }
    }

    private companion object {
        private val REQUEST_TIMEOUT = Duration.ofMinutes(2)
        private val EXTENSIONS = mapOf(
            "image/jpeg" to "jpg",
            "image/png" to "png",
            "image/webp" to "webp",
        )
    }
}

open class CoverDownloadException(message: String, reason: DownloadFailureReason = DownloadFailureReason.SOURCE_FAILED) : DownloadFailure(reason, message)

class CoverTooLargeException : CoverDownloadException("Cover exceeds the upload limit", DownloadFailureReason.TOO_LARGE)
