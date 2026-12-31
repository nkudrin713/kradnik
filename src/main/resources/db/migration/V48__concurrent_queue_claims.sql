-- Drain old workers first. Each unique index validates existing rows and aborts
-- this transactional migration on duplicates, preserving every job.
CREATE UNIQUE INDEX uq_processing_user ON download_jobs (telegram_user_id)
    WHERE status = 'processing';

CREATE UNIQUE INDEX uq_processing_subtitles ON download_jobs ((1))
    WHERE status = 'processing' AND subtitles;

-- Bound the size of both arbitrary text fields. The encoding is fixed for every session.
CREATE FUNCTION queue_text_digest(value text) RETURNS bytea
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
    RETURN sha256(convert_to(value, 'UTF8'));

CREATE UNIQUE INDEX uq_processing_single ON download_jobs
    (platform, queue_text_digest(cache_key), output_type, queue_text_digest(selected_format))
    WHERE status = 'processing' AND workload_type = 'single';

DROP INDEX idx_download_jobs_processing_user;
