package com.nkudrin713.kradnik.source

import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** One short row lock per admission. No database connection is held while contacting the source. */
@Component
class SourceThrottle(
    private val jdbc: JdbcTemplate,
    private val tx: TransactionTemplate,
    @Value("\${download.source-group:default}") private val group: String = "default",
) {
    init {
        require(group.isNotBlank())
    }

    suspend fun <T> run(platform: DownloadPlatform, operation: suspend () -> T): T = withContext(Dispatchers.IO) {
        val token = UUID.randomUUID()
        var admission = acquire(platform, token)
        while (admission.waitMillis > 0) {
            delay(admission.waitMillis)
            admission = acquire(platform, token)
        }
        var limited = false
        var probeSucceeded = false
        try {
            coroutineScope {
                val renewal = launch {
                    while (true) {
                        delay(15000)
                        check(jdbc.update("UPDATE source_permits SET expires_at = now() + interval '60 seconds' WHERE token = ? AND expires_at > now()", token) == 1) {
                            "Source permit expired"
                        }
                    }
                }
                try {
                    operation().also { probeSucceeded = admission.probing }
                } finally {
                    renewal.cancel()
                }
            }
        } catch (error: DownloadFailure) {
            limited = error.rateLimited
            throw error
        } finally {
            withContext(NonCancellable) {
                release(platform.dbValue, token, limited, probeSucceeded)
            }
        }
    }

    private data class State(val paused: Boolean, val probing: Boolean, val waitMillis: Long)

    private fun acquire(platform: DownloadPlatform, token: UUID): State = checkNotNull(
        tx.execute {
            val key = platform.dbValue
            val (limit, spacing) = when (platform) {
                DownloadPlatform.YOUTUBE -> 3 to 500
                DownloadPlatform.VK -> 3 to 300
                DownloadPlatform.INSTAGRAM, DownloadPlatform.THREADS -> 2 to 1000
            }
            jdbc.update("INSERT INTO source_limits(source_group, platform) VALUES (?, ?) ON CONFLICT DO NOTHING", group, key)
            val state = jdbc.queryForObject(
                """
                SELECT resume_at > clock_timestamp(), failures > 0,
                       CASE WHEN next_start > clock_timestamp() THEN ceil(extract(epoch FROM next_start - clock_timestamp()) * 1000) ELSE 0 END
                FROM source_limits WHERE source_group = ? AND platform = ? FOR UPDATE
                """,
                { row, _ -> State(row.getBoolean(1), row.getBoolean(2), row.getLong(3)) },
                group,
                key,
            )!!
            if (state.paused) throw DownloadFailure(DownloadFailureReason.SOURCE_RATE_LIMITED, "Source temporarily paused")
            if (state.waitMillis > 0) return@execute state
            jdbc.update("DELETE FROM source_permits WHERE source_group = ? AND platform = ? AND expires_at <= now()", group, key)
            val active = jdbc.queryForObject("SELECT count(*) FROM source_permits WHERE source_group = ? AND platform = ?", Int::class.java, group, key)!!
            val capacity = if (state.probing) 1 else limit
            if (active >= capacity) return@execute state.copy(waitMillis = 500)
            jdbc.update("INSERT INTO source_permits(token, source_group, platform, expires_at) VALUES (?, ?, ?, clock_timestamp() + interval '60 seconds')", token, group, key)
            jdbc.update("UPDATE source_limits SET next_start = clock_timestamp() + ? * interval '1 millisecond' WHERE source_group = ? AND platform = ?", spacing, group, key)
            state
        },
    )

    private fun release(platform: String, token: UUID, limited: Boolean, probeSucceeded: Boolean) {
        tx.executeWithoutResult {
            if (limited) {
                jdbc.update(
                    """
                    UPDATE source_limits SET failures = least(failures + 1, 3),
                        resume_at = clock_timestamp() + CASE failures WHEN 0 THEN interval '30 seconds'
                            WHEN 1 THEN interval '2 minutes' ELSE interval '5 minutes' END
                    WHERE source_group = ? AND platform = ? AND resume_at <= clock_timestamp()
                    """,
                    group,
                    platform,
                )
            } else if (probeSucceeded) {
                jdbc.update(
                    """
                    UPDATE source_limits SET failures = 0 WHERE source_group = ? AND platform = ?
                      AND failures > 0 AND resume_at <= clock_timestamp()
                      AND EXISTS (SELECT 1 FROM source_permits WHERE token = ? AND expires_at > clock_timestamp())
                    """,
                    group,
                    platform,
                    token,
                )
            }
            jdbc.update("DELETE FROM source_permits WHERE token = ?", token)
        }
    }
}

internal suspend fun <T> SourceThrottle?.limited(platform: DownloadPlatform, operation: suspend () -> T): T = if (this == null) operation() else run(platform, operation)
