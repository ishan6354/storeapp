CREATE TABLE shared_links
(
    id UUID PRIMARY KEY,

    object_id UUID NOT NULL
        REFERENCES objects(id)
            ON DELETE CASCADE,

    created_by UUID NOT NULL
        REFERENCES users(id)
            ON DELETE RESTRICT,

    short_code VARCHAR(32) NOT NULL,

    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    expires_at TIMESTAMPTZ,

    revoked_at TIMESTAMPTZ,

    CONSTRAINT uq_shared_links_short_code
        UNIQUE (short_code),

    CONSTRAINT chk_shared_links_short_code
        CHECK (short_code ~ '^[A-Za-z0-9]{3,32}$'),

    CONSTRAINT chk_shared_links_expiration
        CHECK (
            expires_at IS NULL
            OR expires_at > created_at
        )
);

-- Efficiently retrieve links belonging to an object and its owner.
CREATE INDEX idx_shared_links_object_owner
    ON shared_links(object_id, created_by, created_at DESC);

-- Efficiently locate links that need expiration processing.
CREATE INDEX idx_shared_links_expiration
    ON shared_links(expires_at)
    WHERE revoked_at IS NULL
      AND expires_at IS NOT NULL;