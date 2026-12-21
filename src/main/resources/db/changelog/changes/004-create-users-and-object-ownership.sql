-- Stores registered application users.
CREATE TABLE users
(
    id            UUID PRIMARY KEY,
    email         VARCHAR(320) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,

    role          VARCHAR(20) NOT NULL DEFAULT 'USER'
        CHECK (role IN ('USER', 'ADMIN')),

    enabled       BOOLEAN NOT NULL DEFAULT TRUE,

    created_at    TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Email addresses are unique regardless of letter casing.
CREATE UNIQUE INDEX idx_users_email_lower
    ON users (LOWER(email));

-- Connects every newly created object to its owner.
-- Nullable initially to preserve objects created before authentication.
ALTER TABLE objects
    ADD COLUMN owner_id UUID;

ALTER TABLE objects
    ADD CONSTRAINT fk_objects_owner
        FOREIGN KEY (owner_id)
            REFERENCES users(id)
            ON DELETE RESTRICT;

-- Helps efficiently retrieve objects belonging to a user.
CREATE INDEX idx_objects_owner_id
    ON objects(owner_id);