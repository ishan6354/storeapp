package com.stranger.application.domain;

public enum ChunkReplicaStatus {

    // A replica write or repair operation is in progress.
    PENDING,

    // The replica was successfully stored and verified.
    AVAILABLE,

    // A replica write or repair operation failed.
    FAILED,

    // The node explicitly confirmed that the chunk does not exist.
    MISSING,

    // The chunk exists, but its contents failed integrity verification.
    CORRUPT
}