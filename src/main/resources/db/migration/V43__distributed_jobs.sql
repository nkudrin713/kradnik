-- Drain the single-instance release before migrating. An old in-flight send cannot be replayed safely.
ALTER TABLE download_jobs
    ADD COLUMN worker_id uuid,
    ADD COLUMN lease_token uuid,
    ADD COLUMN lease_expires_at timestamptz,
    ADD COLUMN attempts integer NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at timestamptz,
    ADD COLUMN recovery_notice boolean NOT NULL DEFAULT false,
    ADD COLUMN delivery_pending boolean NOT NULL DEFAULT false;

UPDATE download_jobs SET delivery_pending = true, lease_expires_at = now() WHERE status = 'processing';
CREATE INDEX idx_jobs_expiring ON download_jobs (lease_expires_at) WHERE status = 'processing';
CREATE INDEX idx_jobs_notice ON download_jobs(id) WHERE recovery_notice;
CREATE INDEX idx_jobs_owner ON download_jobs (worker_id) WHERE status = 'processing';

CREATE FUNCTION notify_queue_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status = 'queued' THEN
        PERFORM pg_notify('job_available', NEW.workload_type);
    ELSIF NEW.status = 'cancelled_by_user' THEN
        PERFORM pg_notify('job_cancelled', NEW.id::text);
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'processing' AND NEW.status <> 'processing' THEN
        PERFORM pg_notify('job_finished', NEW.id::text);
    END IF;
    RETURN NULL;
END;
$$;
CREATE TRIGGER queue_change AFTER INSERT OR UPDATE OF status ON download_jobs
    FOR EACH ROW EXECUTE FUNCTION notify_queue_change();

CREATE FUNCTION notify_platform_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('platform_changed', NEW.platform);
    RETURN NULL;
END;
$$;
CREATE TRIGGER platform_change AFTER UPDATE ON platform_availability
    FOR EACH ROW EXECUTE FUNCTION notify_platform_change();
