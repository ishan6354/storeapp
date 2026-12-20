package com.stranger.application.api.dto.response;

import java.time.Instant;

// Represents the health information received from a storage node.
public record StorageNodeHealthResponse(

        String nodeId,

        String status,

        Instant timestamp,

        boolean storageWritable,

        boolean sufficientSpace,

        long usableSpaceBytes,

        String detail

) {
}
