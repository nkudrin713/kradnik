package com.nkudrin713.kradnik.queue

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.util.UUID

interface DownloadJobRepository : JpaRepository<DownloadJobEntity, Long> {
    @Query(
        """
        SELECT new com.nkudrin713.kradnik.queue.QueuedJob(
            job.id, job.telegramChatId, job.telegramStatusMessageId, job.telegramInlineMessageId, job.language, job.workloadType)
        FROM DownloadJob job WHERE job.status = :status ORDER BY job.createdAt, job.id
        """,
    )
    fun findQueue(status: DownloadJobStatus): List<QueuedJob>

    @Query("SELECT job.status FROM DownloadJob job WHERE job.id = :jobId")
    fun statusOf(jobId: Long): DownloadJobStatus?

    @Query("SELECT EXISTS(SELECT 1 FROM download_jobs WHERE id = :id AND lease_token = :token AND status = 'processing' AND lease_expires_at > clock_timestamp())", nativeQuery = true)
    fun owns(id: Long, token: UUID): Boolean

    fun existsByTelegramUpdateId(telegramUpdateId: Int): Boolean

    fun existsByRetryOfJobId(retryOfJobId: Long): Boolean

    /** Serializes short claims from both worker pools before checking a user's processing jobs. */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(7262824436563968)) AS locked", nativeQuery = true)
    fun lockQueueClaims(): Int

    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(CAST(:telegramUpdateId AS BIGINT))) AS locked", nativeQuery = true)
    fun lockTelegramUpdate(telegramUpdateId: Int): Int

    @Query(
        value = """
        WITH picked AS (
            SELECT queued.id FROM download_jobs queued
            WHERE queued.status = 'queued' AND queued.workload_type = :workload
              AND (:capacity = 0 OR (SELECT count(*) FROM download_jobs busy
                   WHERE busy.status = 'processing' AND busy.workload_type = :workload) < :capacity)
              AND (queued.next_attempt_at IS NULL OR queued.next_attempt_at <= now())
              AND (NOT EXISTS (
                  SELECT 1 FROM source_limits limits WHERE limits.source_group = :sourceGroup
                    AND limits.platform = queued.platform AND limits.resume_at > now()
              ) OR (queued.workload_type = 'single' AND EXISTS (
                  SELECT 1 FROM download_jobs cached WHERE cached.status = 'completed'
                    AND cached.workload_type = 'single' AND cached.telegram_file_id IS NOT NULL
                    AND cached.platform = queued.platform AND cached.cache_key = queued.cache_key
                    AND cached.output_type = queued.output_type AND cached.selected_format = queued.selected_format
              )))
              AND NOT EXISTS (
                  SELECT 1 FROM download_jobs active
                  WHERE active.status = 'processing'
                    AND (active.telegram_user_id = queued.telegram_user_id OR (queued.subtitles AND active.subtitles)
                      OR (queued.workload_type = 'single' AND active.workload_type = 'single'
                        AND active.platform = queued.platform AND active.cache_key = queued.cache_key
                        AND active.output_type = queued.output_type AND active.selected_format = queued.selected_format))
              )
            ORDER BY queued.created_at, queued.id
            FOR UPDATE OF queued SKIP LOCKED
            LIMIT 1
        )
        UPDATE download_jobs
        SET status = 'processing', worker_id = :worker, lease_token = :token,
            lease_expires_at = clock_timestamp() + interval '60 seconds',
            attempts = attempts + 1, next_attempt_at = NULL, started_at = now(), updated_at = now()
        FROM picked
        WHERE download_jobs.id = picked.id
        RETURNING download_jobs.*
    """,
        nativeQuery = true,
    )
    fun claimNext(workload: String, worker: UUID, token: UUID, capacity: Int, sourceGroup: String): DownloadJobEntity?

    @Query(
        value = """
        SELECT (
            SELECT COUNT(*) FROM download_jobs preceding
            WHERE preceding.status = 'queued' AND preceding.workload_type = target.workload_type
              AND (preceding.created_at, preceding.id) < (target.created_at, target.id)
        ) + 1
        FROM download_jobs target
        WHERE target.id = :jobId AND target.status = 'queued'
        """,
        nativeQuery = true,
    )
    fun queuePosition(jobId: Long): Long?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT job FROM DownloadJob job WHERE job.id = :jobId")
    fun findForUpdate(jobId: Long): DownloadJobEntity?

    @Modifying
    @Query(
        value = """
        UPDATE download_jobs
        SET status = 'cancelled_by_user', completed_at = now(), updated_at = now(),
            error_message = NULL
        WHERE id = :jobId AND telegram_user_id = :telegramUserId
          AND status IN ('queued', 'processing')
    """,
        nativeQuery = true,
    )
    fun cancelByUser(jobId: Long, telegramUserId: Long): Int

    @Modifying
    @Query(
        value = """
        UPDATE download_jobs
        SET status = 'completed', delivery_pending = false, telegram_file_id = :telegramFileId, cache_key = coalesce(:adjustedKey, cache_key),
            error_message = NULL, completed_at = now(), updated_at = now()
        WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp()
    """,
        nativeQuery = true,
    )
    fun complete(jobId: Long, token: UUID, telegramFileId: String, adjustedKey: String?): Int

    @Modifying
    @Query(
        value = """
        UPDATE download_jobs
        SET status = 'failed', error_message = :errorMessage,
            completed_at = now(), updated_at = now()
        WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp()
    """,
        nativeQuery = true,
    )
    fun fail(jobId: Long, token: UUID, errorMessage: String): Int

    @Modifying
    @Query(
        value = """
        UPDATE download_jobs
        SET status = CASE WHEN delivery_pending OR attempts >= 3 THEN 'failed' ELSE 'queued' END,
            recovery_notice = delivery_pending OR attempts >= 3,
            error_message = CASE WHEN delivery_pending THEN 'Delivery unconfirmed'
                                 WHEN attempts >= 3 THEN 'Worker attempts exhausted' END,
            completed_at = CASE WHEN delivery_pending OR attempts >= 3 THEN now() END,
            next_attempt_at = now() + CASE WHEN attempts <= 1 THEN interval '10 seconds' ELSE interval '30 seconds' END,
            worker_id = NULL, lease_token = NULL, lease_expires_at = NULL, started_at = NULL, updated_at = now()
        WHERE status = 'processing' AND lease_expires_at <= clock_timestamp()
    """,
        nativeQuery = true,
    )
    fun recoverExpired(): Int

    @Query("SELECT * FROM download_jobs WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp() FOR UPDATE", nativeQuery = true)
    fun lockOwned(jobId: Long, token: UUID): DownloadJobEntity?

    @Modifying
    @Query("UPDATE download_jobs SET delivery_pending = :pending WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp()", nativeQuery = true)
    fun delivery(jobId: Long, token: UUID, pending: Boolean): Int

    @Query(
        value = """
        SELECT * FROM download_jobs
        WHERE cache_key = :cacheKey AND status = 'completed' AND telegram_file_id IS NOT NULL
          AND workload_type = 'single' AND platform = :platform AND output_type = :output
          AND selected_format = :format
        ORDER BY completed_at DESC LIMIT 1
    """,
        nativeQuery = true,
    )
    fun findCachedCompletedJob(cacheKey: String, platform: String, output: String, format: String): DownloadJobEntity?

    @Query(
        value = """
        SELECT DISTINCT ON (cache_key) cache_key AS identity, telegram_file_id AS "fileId"
        FROM download_jobs
        WHERE platform = :platform AND cache_key IN (:keys) AND workload_type = 'single'
          AND output_type = 'audio' AND status = 'completed' AND telegram_file_id IS NOT NULL
        ORDER BY cache_key, completed_at DESC, id DESC
        """,
        nativeQuery = true,
    )
    fun findAudioFiles(platform: String, keys: Set<String>): List<CachedFile>

    @Query(
        value = """
        SELECT DISTINCT ON (entry->>'videoId') entry->>'videoId' AS identity, result->>'fileId' AS "fileId"
        FROM download_jobs job
        CROSS JOIN LATERAL jsonb_array_elements(job.playlist_entries_json::jsonb) entry
        JOIN LATERAL jsonb_array_elements(job.playlist_results_json::jsonb) result
          ON result->>'position' = entry->>'position'
        WHERE job.status = 'completed' AND job.workload_type = 'playlist_audio'
          AND job.platform = :platform AND job.playlist_delivery_mode = 'AUDIO_MESSAGES'
          AND lower(coalesce(entry->>'platform', 'youtube')) = :platform
          AND job.download_preset = :preset AND job.selected_format = :format
          AND job.download_extra_args::jsonb = CAST(:args AS jsonb)
          AND entry->>'videoId' IN (:ids) AND result->>'fileId' IS NOT NULL
        ORDER BY entry->>'videoId', job.completed_at DESC, job.id DESC, entry->>'position'
        """,
        nativeQuery = true,
    )
    fun findPlaylistFiles(platform: String, ids: Set<String>, preset: String, format: String, args: String): List<CachedFile>
}

interface CachedFile {
    val identity: String
    val fileId: String
}
