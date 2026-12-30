package com.stranger.application.repository;

import java.util.UUID;

// Contains the identity of a chunk that has too many healthy replicas.
public interface OverReplicatedChunkProjection {

    UUID getObjectId();

    Integer getChunkNumber();
}
