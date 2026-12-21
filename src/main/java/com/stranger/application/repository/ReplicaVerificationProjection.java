package com.stranger.application.repository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

// Contains only the information required to verify one replica.
public interface ReplicaVerificationProjection {

    UUID getObjectId();

    Integer getChunkNumber();

    String getNodeId();

    Long getExpectedSizeBytes();

    String getExpectedChecksumSha256();

}