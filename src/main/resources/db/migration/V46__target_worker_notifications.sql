-- Registrations are hints only. A session must be listening before advertising its slots.
CREATE UNLOGGED TABLE queue_listeners (
    worker_id uuid PRIMARY KEY,
    backend_pid integer NOT NULL,
    singles integer NOT NULL,
    playlists integer NOT NULL
);

CREATE VIEW live_queue_listeners AS
SELECT listener.*
FROM queue_listeners listener
JOIN pg_stat_activity backend ON backend.pid = listener.backend_pid
    AND backend.datname = current_database()
    AND backend.application_name = 'kradnik-listener-' || listener.worker_id;

CREATE FUNCTION wake_queue_worker(workload text) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    target uuid;
BEGIN
    -- Join sessions first so slot counts cannot be repeated for each PostgreSQL backend.
    WITH listeners AS MATERIALIZED (SELECT * FROM live_queue_listeners)
    SELECT listener.worker_id INTO target
    FROM listeners listener
    WHERE CASE workload WHEN 'single' THEN listener.singles ELSE listener.playlists END >
        (SELECT count(*) FROM download_jobs active
         WHERE active.status = 'processing' AND active.worker_id = listener.worker_id
           AND active.workload_type = workload)
    ORDER BY random()
    LIMIT 1;

    IF target IS NOT NULL THEN
        PERFORM pg_notify('jobs_' || target, workload);
    END IF;
END;
$$;

-- Pick one initial listener per pool. Claims relay the wakeup while work remains.
DROP TRIGGER queue_change ON download_jobs;

CREATE FUNCTION notify_queue_insert() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM wake_queue_worker(kind)
    FROM (SELECT DISTINCT workload_type AS kind FROM inserted
          WHERE status = 'queued' AND (next_attempt_at IS NULL OR next_attempt_at <= now())) due;
    RETURN NULL;
END;
$$;

CREATE TRIGGER queue_insert AFTER INSERT ON download_jobs
    REFERENCING NEW TABLE AS inserted
    FOR EACH STATEMENT EXECUTE FUNCTION notify_queue_insert();

CREATE TRIGGER queue_change AFTER UPDATE OF status ON download_jobs
    FOR EACH ROW EXECUTE FUNCTION notify_queue_change();

CREATE OR REPLACE FUNCTION notify_queue_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    kind text;
BEGIN
    IF OLD.status = 'processing' AND NEW.status <> 'processing' THEN
        IF NEW.status = 'cancelled_by_user' AND OLD.worker_id IS NOT NULL THEN
            PERFORM pg_notify('jobs_' || OLD.worker_id, 'cancel:' || NEW.id);
        END IF;
        -- A user's next job may belong to the other pool.
        FOREACH kind IN ARRAY ARRAY['single', 'playlist_audio'] LOOP
            IF EXISTS (SELECT FROM download_jobs WHERE status = 'queued' AND workload_type = kind
                       AND (next_attempt_at IS NULL OR next_attempt_at <= now())) THEN
                PERFORM wake_queue_worker(kind);
            END IF;
        END LOOP;
    ELSIF NEW.status = 'queued' AND (NEW.next_attempt_at IS NULL OR NEW.next_attempt_at <= now()) THEN
        PERFORM wake_queue_worker(NEW.workload_type);
    ELSIF OLD.status = 'queued' AND NEW.status = 'processing' AND EXISTS (
        SELECT FROM download_jobs WHERE status = 'queued' AND workload_type = NEW.workload_type
            AND (next_attempt_at IS NULL OR next_attempt_at <= now())
    ) THEN
        -- NOTIFY coalesces identical payloads in a transaction. Keep a burst moving.
        PERFORM wake_queue_worker(NEW.workload_type);
    END IF;
    RETURN NULL;
END;
$$;
