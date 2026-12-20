package com.stranger.storagenode.api.response;

import java.time.Instant;

// Contains the node's identity and actual storage readiness information.
public record NodeHealthResponse(

        String nodeId,

        // UP means the node is ready to accept storage operations.
        String status,

        Instant timestamp,

        boolean storageWritable,

        boolean sufficientSpace,

        long usableSpaceBytes,

        String detail

) {
}