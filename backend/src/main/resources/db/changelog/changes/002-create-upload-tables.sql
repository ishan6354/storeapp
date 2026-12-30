CREATE TABLE upload_sessions
(
    id          UUID PRIMARY KEY,
    object_id   UUID NOT NULL UNIQUE REFERENCES objects(id) ON DELETE CASCADE,
    chunk_size  BIGINT NOT NULL CHECK (chunk_size > 0),
    total_parts INTEGER NOT NULL CHECK (total_parts > 0),

    status      VARCHAR(20) NOT NULL DEFAULT 'IN_PROGRESS'
        CHECK (status IN (
                          'IN_PROGRESS',
                          'COMPLETING',
                          'COMPLETED',
                          'ABORTED',
                          'EXPIRED'
            )),

    expires_at  TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completion_lease_until TIMESTAMP WITH TIME ZONE

);
CREATE INDEX idx_upload_sessions_expires_at
    ON upload_sessions(expires_at)
    WHERE status IN ('IN_PROGRESS', 'COMPLETING');

CREATE INDEX idx_upload_sessions_completion_lease
    ON upload_sessions(completion_lease_until)
    WHERE status = 'COMPLETING';

CREATE TABLE upload_parts
(
    upload_id       UUID        NOT NULL
        REFERENCES upload_sessions(id)
            ON DELETE CASCADE,

    part_number     INTEGER     NOT NULL CHECK (part_number > 0),
    size_bytes      BIGINT      NOT NULL CHECK (size_bytes >= 0),

    checksum_sha256 VARCHAR(64) NOT NULL
        CHECK (checksum_sha256 ~ '^[0-9a-fA-F]{64}$'),

    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    PRIMARY KEY (upload_id, part_number)
);

