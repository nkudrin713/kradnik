package com.nkudrin713.kradnik.queue

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.NativeQuery
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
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

    // A capped pool must count processing jobs in a new statement after acquiring its lock.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun tryClaim(workload: String, worker: UUID, capacity: Int, sourceGroup: String): ClaimedJob? {
        if (capacity > 0 && lockCappedPool(workload) == null) return null
        val (job, hasMore) = claimNext(workload, worker, UUID.randomUUID(), capacity, sourceGroup).singleOrNull() ?: return null
        return ClaimedJob((job as DownloadJobEntity).toJob(), hasMore as Boolean)
    }

    @Query(
        value = """
        SELECT 1 FROM (
            SELECT pg_advisory_xact_lock(726282, CASE WHEN :workload = 'single' THEN 1 ELSE 2 END)
            WHERE EXISTS (
                SELECT FROM download_jobs WHERE status = 'queued' AND workload_type = :workload
                    AND (next_attempt_at IS NULL OR next_attempt_at <= now())
            )
        ) locked
        """,
        nativeQuery = true,
    )
    fun lockCappedPool(workload: String): Int?

    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(CAST(:telegramUpdateId AS BIGINT))) AS locked", nativeQuery = true)
    fun lockTelegramUpdate(telegramUpdateId: Int): Int

    @NativeQuery(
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
              ) OR (queued.workload_type = 'single' AND (
                  SELECT TRUE FROM download_jobs cached WHERE cached.status = 'completed'
                    AND cached.workload_type = 'single' AND cached.telegram_file_id IS NOT NULL
                    AND cached.platform = queued.platform AND cached.cache_key = queued.cache_key
                    AND cached.output_type = queued.output_type AND cached.selected_format = queued.selected_format
                  LIMIT 1
              )))
              AND queued.telegram_user_id NOT IN (
                  SELECT telegram_user_id FROM download_jobs WHERE status = 'processing'
              )
              AND (NOT queued.subtitles OR NOT EXISTS (
                  SELECT FROM download_jobs WHERE status = 'processing' AND subtitles
              ))
              AND (queued.workload_type <> 'single' OR NOT EXISTS (
                  SELECT FROM download_jobs active
                  WHERE active.status = 'processing' AND active.workload_type = 'single'
                    AND active.platform = queued.platform AND active.output_type = queued.output_type
                    AND active.cache_key = queued.cache_key AND active.selected_format = queued.selected_format
              ))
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
        RETURNING download_jobs.*, EXISTS (
            SELECT FROM (
                SELECT id FROM download_jobs
                WHERE status = 'queued' AND workload_type = :workload
                  AND (next_attempt_at IS NULL OR next_attempt_at <= now())
                ORDER BY created_at
                LIMIT 2
            ) due WHERE due.id <> download_jobs.id
        ) AS has_more
    """,
        sqlResultSetMapping = "DownloadClaim",
    )
    fun claimNext(workload: String, worker: UUID, token: UUID, capacity: Int, sourceGroup: String): List<Array<Any>>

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

    @Modifying
    @Query(
        value = """
        UPDATE download_jobs SET updated_at = now(), playlist_results_json = CASE
            WHEN playlist_results_json::jsonb @> jsonb_build_array(jsonb_build_object('position', CAST(:position AS integer)))
                THEN playlist_results_json
            ELSE CAST(playlist_results_json::jsonb || CAST(:result AS jsonb) AS text)
        END
        WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp()
        """,
        nativeQuery = true,
    )
    fun appendPlaylistResult(jobId: Long, token: UUID, position: Int, result: String): Int

    @Query(
        value = """
        SELECT playlist_results_json FROM download_jobs
        WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp()
        FOR UPDATE
        """,
        nativeQuery = true,
    )
    fun lockPlaylistResults(jobId: Long, token: UUID): String?

    @Modifying
    @Query(
        value = """
        UPDATE download_jobs SET playlist_results_json = :results, updated_at = now(),
            delivery_pending = delivery_pending AND NOT :confirmed
        WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp()
        """,
        nativeQuery = true,
    )
    fun replacePlaylistResults(jobId: Long, token: UUID, results: String, confirmed: Boolean): Int

    @Modifying
    @Query("UPDATE download_jobs SET delivery_pending = :pending WHERE id = :jobId AND status = 'processing' AND lease_token = :token AND lease_expires_at > clock_timestamp()", nativeQuery = true)
    fun delivery(jobId: Long, token: UUID, pending: Boolean): Int

    @Query(
        value = """
        SELECT telegram_file_id FROM download_jobs
        WHERE cache_key = :cacheKey AND status = 'completed' AND telegram_file_id IS NOT NULL
          AND workload_type = 'single' AND platform = :platform AND output_type = :output
          AND selected_format = :format
        ORDER BY completed_at DESC LIMIT 1
    """,
        nativeQuery = true,
    )
    fun findCachedReceipt(cacheKey: String, platform: String, output: String, format: String): String?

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
        SELECT DISTINCT ON (f.video_id) f.video_id AS identity, f.file_id AS "fileId"
        FROM playlist_audio_files f
        JOIN download_jobs job ON job.id = f.job_id
        WHERE queue_text_digest(f.video_id) = ANY (ARRAY(SELECT queue_text_digest(id) FROM unnest(CAST(:ids AS text[])) id))
          AND f.video_id = ANY (CAST(:ids AS text[])) AND job.platform = :platform
          AND job.download_preset = :preset AND job.selected_format = :format
          AND job.download_extra_args::jsonb = CAST(:args AS jsonb)
        ORDER BY f.video_id, job.completed_at DESC, job.id DESC, f.position
        """,
        nativeQuery = true,
    )
    fun findPlaylistFiles(platform: String, ids: Array<String>, preset: String, format: String, args: String): List<CachedFile>
}

interface CachedFile {
    val identity: String
    val fileId: String
}
