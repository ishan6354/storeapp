package com.stranger.application.api.dto;

// Represents the distribution state of an individual uploaded chunk.
public enum ChunkDistributionState {

    // The browser has not uploaded this part yet.
    NOT_UPLOADED,

    // The part has been received but distribution hasn't started.
    WAITING_FOR_DISTRIBUTION,

    // At least one replica is currently being stored.
    DISTRIBUTING,

    // The required number of replicas is available.
    DISTRIBUTED,

    // A previous distribution attempt failed and needs retrying.
    RETRY_REQUIRED
}
