package com.stranger.application.repository;

import java.util.UUID;

// Represents a logical chunk that currently has fewer
// available replicas than the configured replication factor.
public interface UnderReplicatedChunkProjection {

    UUID getObjectId();

    Integer getChunkNumber();

    Long getSizeBytes();

    String getChecksumSha256();

    Long getAvailableReplicas();
}
