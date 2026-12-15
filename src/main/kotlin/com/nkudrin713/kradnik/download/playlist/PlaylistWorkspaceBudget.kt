package com.nkudrin713.kradnik.download.playlist

import com.nkudrin713.kradnik.download.domain.DownloadFailure
import com.nkudrin713.kradnik.download.domain.DownloadFailureReason
import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.workspace.workspaceExceedsLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

private const val MIN_FREE_BYTES = 64L * 1024 * 1024

@Component
class PlaylistWorkspaceBudget(private val uploadLimits: TelegramUploadLimits) {
    private val maxBytes = uploadLimits.maxUploadBytes * 3

    suspend fun check(root: Path) = withContext(Dispatchers.IO) {
        if (workspaceExceedsLimit(root, maxBytes, countLinkedFiles = false)) throw PlaylistSizeLimitException()
        requireFreeSpace(root)
    }

    suspend fun checkItem(directory: Path) = withContext(Dispatchers.IO) {
        requireFreeSpace(directory)
        if (workspaceExceedsLimit(directory, maxBytes, uploadLimits.maxUploadBytes)) {
            throw DownloadRejectedException("Playlist item exceeds size limit")
        }
    }

    private fun requireFreeSpace(directory: Path) {
        if (Files.getFileStore(directory).usableSpace < MIN_FREE_BYTES) throw DownloadFailure(DownloadFailureReason.DISK_FULL, "Playlist workspace is full")
    }
}

internal suspend fun <T> monitorWorkspace(check: suspend () -> Unit, action: suspend () -> T): T = coroutineScope {
    check()
    val monitor = launch {
        while (true) {
            delay(250)
            check()
        }
    }
    try {
        action()
    } finally {
        monitor.cancelAndJoin()
    }
}
