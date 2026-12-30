CREATE TABLE pending_menus (
    update_id integer PRIMARY KEY,
    command_json text NOT NULL,
    message_id integer,
    inline_id text,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE worker_instances (
    instance_id uuid PRIMARY KEY,
    role text NOT NULL,
    version text NOT NULL,
    heartbeat timestamptz NOT NULL DEFAULT now(),
    listening boolean NOT NULL,
    heap_bytes bigint NOT NULL,
    snapshot text NOT NULL
);

CREATE TABLE telegram_throttle (
    id boolean PRIMARY KEY DEFAULT true CHECK (id),
    resume_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO telegram_throttle DEFAULT VALUES;
