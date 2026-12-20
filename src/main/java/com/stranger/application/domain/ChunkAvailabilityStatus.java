package com.stranger.application.domain;

// Describes whether a logical chunk can currently be retrieved
// and whether its desired replication factor is satisfied.
public enum ChunkAvailabilityStatus {

    // Enough healthy replicas are available.
    HEALTHY,

    // At least one replica is available, but replication is below target.
    DEGRADED,

    // Replica records exist, but their storage nodes are unreachable.
    TEMPORARILY_UNAVAILABLE,

    // No usable copy is known, but permanent loss has not been established.
    NO_VERIFIED_COPY,

    // Every recorded replica has been positively confirmed missing or corrupt.
    CONFIRMED_LOSS
}
