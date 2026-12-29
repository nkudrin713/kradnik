package com.nkudrin713.kradnik.workspace

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Run on an IO thread. Never recurse into linked directories. */
internal suspend fun workspaceExceedsLimit(
    root: Path,
    maxBytes: Long,
    maxFileBytes: Long = maxBytes,
    countLinkedFiles: Boolean = true,
): Boolean = withContext(Dispatchers.IO) {
    val context = currentCoroutineContext()
    var remaining = maxBytes
    var exceeded = false
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                context.ensureActive()
                val size = when {
                    attrs.isRegularFile -> attrs.size()

                    attrs.isSymbolicLink && countLinkedFiles && Files.isRegularFile(file) -> try {
                        Files.size(file)
                    } catch (_: NoSuchFileException) {
                        return FileVisitResult.CONTINUE
                    }

                    else -> return FileVisitResult.CONTINUE
                }
                if (size > maxFileBytes || size > remaining) {
                    exceeded = true
                    return FileVisitResult.TERMINATE
                }
                remaining -= size
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, error: IOException): FileVisitResult {
                // A downloader can rename or remove a partial file during a scan.
                if (error is NoSuchFileException) return FileVisitResult.CONTINUE
                throw error
            }
        },
    )
    exceeded
}
