package com.nkudrin713.kradnik.download

/** Semantic failures retain the original exception and can be presented without importing individual downloaders. */
open class DownloadFailure(
    val reason: DownloadFailureReason,
    message: String,
    cause: Throwable? = null,
    val rateLimited: Boolean = reason == DownloadFailureReason.SOURCE_RATE_LIMITED,
    val playlistFailure: PlaylistItemFailure = PlaylistItemFailure.forReason(reason),
) : RuntimeException(message, cause)

enum class DownloadFailureReason {
    AUTHENTICATION_REQUIRED,
    SOURCE_UNAVAILABLE,
    SOURCE_RATE_LIMITED,
    SOURCE_REQUEST_FAILED,
    SOURCE_TIMEOUT,
    FORMAT_UNAVAILABLE,
    METADATA_UNAVAILABLE,
    SOURCE_FAILED,
    TOO_LARGE,
    PROCESSING_FAILED,
    STORAGE_UNAVAILABLE,
    DISK_FULL,
    ARCHIVE_FAILED,
    DELIVERY_FAILED,
    DATABASE_FAILED,
}

class DownloadRejectedException(message: String) : DownloadFailure(DownloadFailureReason.TOO_LARGE, message)

class UnsupportedUrlException(message: String) : RuntimeException(message)

class PlaylistSizeLimitException(cause: Throwable? = null) : DownloadFailure(DownloadFailureReason.TOO_LARGE, "Playlist archive exceeds the size or workspace limit", cause)
