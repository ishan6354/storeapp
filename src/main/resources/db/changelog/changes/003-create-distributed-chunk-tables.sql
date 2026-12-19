CREATE TABLE object_chunks
(
    object_id       UUID        NOT NULL
                                REFERENCES objects(id)
                                ON DELETE CASCADE,

    chunk_number    INTEGER     NOT NULL CHECK (chunk_number > 0),
    size_bytes      BIGINT      NOT NULL CHECK (size_bytes >= 0),

    checksum_sha256 VARCHAR(64) NOT NULL
                                CHECK (checksum_sha256 ~ '^[0-9a-f]{64}$'),

    created_at      TIMESTAMPTZ NOT NULL,

    PRIMARY KEY (object_id, chunk_number)
);


CREATE TABLE object_chunk_replicas
(
    object_id    UUID         NOT NULL,
    chunk_number INTEGER      NOT NULL,
    node_id      VARCHAR(100) NOT NULL,

    status       VARCHAR(20)  NOT NULL
                              CHECK (status IN ('PENDING', 'AVAILABLE', 'FAILED')),

    created_at   TIMESTAMPTZ NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL,

    -- A node can have only one replica of a particular chunk.
    PRIMARY KEY (object_id, chunk_number, node_id),

    -- Every replica must belong to an existing logical chunk.
    FOREIGN KEY (object_id, chunk_number)
        REFERENCES object_chunks(object_id, chunk_number)
        ON DELETE CASCADE
);


-- Helps locate replicas belonging to a particular node and status.
CREATE INDEX idx_chunk_replicas_node_status
    ON object_chunk_replicas(node_id, status);