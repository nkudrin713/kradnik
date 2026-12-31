CREATE TABLE playlist_audio_files (
    job_id bigint NOT NULL REFERENCES download_jobs(id) ON DELETE CASCADE,
    video_id text NOT NULL,
    position text NOT NULL,
    file_id text NOT NULL
);

CREATE VIEW completed_playlist_files AS
SELECT job.id AS job_id, entry->>'videoId' AS video_id, entry->>'position' AS position, result->>'fileId' AS file_id
FROM download_jobs job
CROSS JOIN LATERAL jsonb_array_elements(job.playlist_entries_json::jsonb) entry
JOIN LATERAL jsonb_array_elements(job.playlist_results_json::jsonb) result
    ON result->>'position' = entry->>'position'
WHERE job.status = 'completed' AND job.workload_type = 'playlist_audio'
    AND job.playlist_delivery_mode = 'AUDIO_MESSAGES'
    AND lower(coalesce(entry->>'platform', 'youtube')) = job.platform
    AND entry->>'videoId' IS NOT NULL AND result->>'fileId' IS NOT NULL;

INSERT INTO playlist_audio_files SELECT * FROM completed_playlist_files;
CREATE INDEX idx_playlist_files_job ON playlist_audio_files (job_id);
CREATE INDEX idx_playlist_files_video ON playlist_audio_files (queue_text_digest(video_id));

CREATE FUNCTION refresh_playlist_files() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.status = 'completed' AND OLD.workload_type = 'playlist_audio' THEN
        DELETE FROM playlist_audio_files WHERE job_id = NEW.id;
    END IF;
    IF NEW.status = 'completed' AND NEW.workload_type = 'playlist_audio' THEN
        INSERT INTO playlist_audio_files SELECT * FROM completed_playlist_files WHERE job_id = NEW.id;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER insert_playlist_files AFTER INSERT ON download_jobs
    FOR EACH ROW WHEN (NEW.status = 'completed' AND NEW.workload_type = 'playlist_audio')
    EXECUTE FUNCTION refresh_playlist_files();

CREATE TRIGGER update_playlist_files
    AFTER UPDATE OF status, workload_type, playlist_delivery_mode, platform, playlist_entries_json, playlist_results_json ON download_jobs
    FOR EACH ROW WHEN ((OLD.status = 'completed' AND OLD.workload_type = 'playlist_audio')
        OR (NEW.status = 'completed' AND NEW.workload_type = 'playlist_audio'))
    EXECUTE FUNCTION refresh_playlist_files();
