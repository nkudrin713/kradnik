package com.nkudrin713.kradnik.workspace

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

@Component
class WorkDirCleaner(
    @Value($$"${download.work-dir:/tmp/kradnik-downloads}") workDir: String,
    private val jdbc: org.springframework.jdbc.core.JdbcTemplate? = null,
) {
    private val root = Path.of(workDir)
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        require(root.isAbsolute && root.normalize().parent != null) {
            "download.work-dir must be an absolute, dedicated directory below the filesystem root"
        }
    }

    /**
     * Creates a fresh job directory beneath the configured workspace root, creating the root if necessary.
     * Fails if the job directory already exists so a new attempt cannot reuse an interrupted download.
     */
    fun create(jobId: Long, token: java.util.UUID? = null): Path {
        Files.createDirectories(root)
        if (Files.getFileStore(root).usableSpace < 64L * 1024 * 1024) {
            throw com.nkudrin713.kradnik.download.DownloadFailure(com.nkudrin713.kradnik.download.DownloadFailureReason.DISK_FULL, "Download workspace is full")
        }
        return Files.createDirectory(root.resolve(if (token == null) "$jobId" else "$jobId-$token"))
    }

    /** Only expired workspaces from this service. A failed database lookup leaves the files untouched. */
    fun cleanInterruptedJobs() {
        if (!Files.isDirectory(root)) return
        val cutoff = System.currentTimeMillis() - 3_600_000
        Files.list(root).use { paths ->
            paths.forEach { path ->
                val name = path.fileName.toString()
                val id = name.substringBefore('-').toLongOrNull() ?: return@forEach
                if (!Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@forEach
                if (Files.getLastModifiedTime(path).toMillis() >= cutoff) return@forEach
                val token = name.substringAfter('-', "")
                if (token.isNotEmpty() && runCatching { java.util.UUID.fromString(token) }.isFailure) return@forEach
                val live = jdbc?.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM download_jobs WHERE id = ? AND status = 'processing' AND lease_token::text = ?)",
                    Boolean::class.java,
                    id,
                    token,
                )
                if (live == false) deleteRecursively(path)
            }
        }
    }

    /**
     * Deletes children before their parent without following directory symlinks; an absent path is a no-op.
     * Logs deletion failures instead of failing the job. Callers must supply a disposable workspace path:
     * this method does not verify that [path] is beneath the configured root.
     */
    fun deleteRecursively(path: Path) {
        try {
            if (!Files.exists(path)) return
            Files.walk(path).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        } catch (error: Exception) {
            logger.warn("Could not remove download workspace: {}", path, error)
        }
    }
}
