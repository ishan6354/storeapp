CREATE TABLE objects
(
    id                UUID PRIMARY KEY,
    original_filename VARCHAR(255) NOT NULL,
    content_type      VARCHAR(255),
    size_bytes        BIGINT NOT NULL CHECK (size_bytes >= 0),
    checksum_sha256   VARCHAR(64),
    status            VARCHAR(20) NOT NULL,
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    storage_mode      VARCHAR(20) NOT NULL DEFAULT 'LOCAL',
    deletion_lease_token UUID,
    deletion_lease_until TIMESTAMPTZ
);