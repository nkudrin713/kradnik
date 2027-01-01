CREATE TABLE group_transcription_settings (
    chat_id bigint PRIMARY KEY,
    enabled boolean NOT NULL,
    admin boolean NOT NULL,
    revision bigint NOT NULL DEFAULT 1,
    event_time bigint NOT NULL DEFAULT 0,
    active_since bigint NOT NULL DEFAULT 0,
    migrated_to bigint,
    next_send timestamptz,
    last_claim timestamptz
);

CREATE TABLE transcription_jobs (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chat_id bigint NOT NULL REFERENCES group_transcription_settings,
    message_id integer NOT NULL,
    thread_id bigint,
    file_id text,
    kind text NOT NULL CHECK (kind IN ('voice', 'video_notes')),
    protected_content boolean NOT NULL,
    language text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'queued',
    owner uuid,
    lease_until timestamptz,
    UNIQUE (chat_id, message_id)
);
CREATE INDEX transcription_pending ON transcription_jobs (chat_id, id) WHERE file_id IS NOT NULL;
CREATE INDEX transcription_queue ON transcription_jobs (id) WHERE status='queued';
CREATE INDEX transcription_cleanup ON transcription_jobs (created_at);
CREATE UNIQUE INDEX transcription_single_worker ON transcription_jobs ((1)) WHERE owner IS NOT NULL;
