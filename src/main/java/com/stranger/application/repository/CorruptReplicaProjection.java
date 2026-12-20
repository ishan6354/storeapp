package com.stranger.application.repository;

import java.util.UUID;

public interface CorruptReplicaProjection {

    UUID getObjectId();

    Integer getChunkNumber();

    String getNodeId();
}