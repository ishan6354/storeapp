package com.stranger.application.domain;

// Describes the current state of a physical chunk replica.
public enum ChunkReplicaStatus {

    // The coordinator has recorded the intended placement,
    // but the node has not yet confirmed storage.
    PENDING,

    // The node confirmed that it stored the chunk successfully.
    AVAILABLE,

    // The attempt to store this replica failed.
    FAILED
}
