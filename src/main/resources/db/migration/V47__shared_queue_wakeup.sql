-- Drain V46 workers before switching to shared wakeups.
CREATE OR REPLACE FUNCTION notify_queue_insert() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('jobs_ready', kind)
    FROM (SELECT DISTINCT workload_type AS kind FROM inserted
          WHERE status = 'queued' AND (next_attempt_at IS NULL OR next_attempt_at <= now())) due;
    RETURN NULL;
END;
$$;

CREATE OR REPLACE FUNCTION notify_queue_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status = 'queued' AND (NEW.next_attempt_at IS NULL OR NEW.next_attempt_at <= now()) THEN
        PERFORM pg_notify('jobs_ready', NEW.workload_type);
    END IF;

    IF OLD.status = 'processing' AND NEW.status <> 'processing' THEN
        IF NEW.status = 'cancelled_by_user' AND OLD.worker_id IS NOT NULL THEN
            PERFORM pg_notify('jobs_' || OLD.worker_id, 'cancel:' || NEW.id);
        END IF;
        -- The completing slot refills locally. Wake a different pool if it was blocked
        -- by this user or subtitle job. A lost owner cannot refill its own pool.
        PERFORM pg_notify('jobs_ready', kind)
        FROM (VALUES ('single'), ('playlist_audio')) AS pools(kind)
        WHERE (kind <> OLD.workload_type OR NEW.recovery_notice OR NEW.status = 'queued')
          AND EXISTS (SELECT FROM download_jobs q WHERE q.status = 'queued' AND q.workload_type = kind
                      AND (q.next_attempt_at IS NULL OR q.next_attempt_at <= now()));
    END IF;
    RETURN NULL;
END;
$$;

-- Successful claims refill the local pool without invoking a PostgreSQL trigger.
DROP TRIGGER queue_change ON download_jobs;
CREATE TRIGGER queue_change AFTER UPDATE OF status ON download_jobs
    FOR EACH ROW WHEN (OLD.status = 'processing' OR NEW.status = 'queued')
    EXECUTE FUNCTION notify_queue_change();

DROP FUNCTION wake_queue_worker(text);
DROP VIEW live_queue_listeners;
DROP TABLE queue_listeners;
