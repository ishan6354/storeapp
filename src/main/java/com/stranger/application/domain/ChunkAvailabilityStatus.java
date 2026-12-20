package com.stranger.application.domain;

// Describes whether a logical chunk can currently be retrieved
// and whether its desired replication factor is satisfied.
public enum ChunkAvailabilityStatus {

    // The required number of healthy replicas is available.
    HEALTHY,

    // At least one healthy replica exists, but replication is incomplete.
    DEGRADED,

    // Replica metadata exists, but all known copies are on unhealthy nodes.
    TEMPORARILY_UNAVAILABLE,

    // No replica is currently recorded as AVAILABLE.
    // This does not necessarily prove permanent data loss.
    NO_VERIFIED_COPY
}
