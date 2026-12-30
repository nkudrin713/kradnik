CREATE TABLE source_limits (
    source_group text NOT NULL,
    platform text NOT NULL,
    resume_at timestamptz NOT NULL DEFAULT '-infinity',
    next_start timestamptz NOT NULL DEFAULT '-infinity',
    failures integer NOT NULL DEFAULT 0,
    PRIMARY KEY (source_group, platform)
);

CREATE TABLE source_permits (
    token uuid PRIMARY KEY,
    source_group text NOT NULL,
    platform text NOT NULL,
    expires_at timestamptz NOT NULL,
    FOREIGN KEY (source_group, platform) REFERENCES source_limits
);
CREATE INDEX idx_source_permits ON source_permits (source_group, platform, expires_at);
