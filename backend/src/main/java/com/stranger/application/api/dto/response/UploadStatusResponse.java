package com.stranger.application.api.dto.response;

import com.stranger.application.domain.UploadStatus;

import java.util.List;
import java.util.UUID;

// Provides the complete upload and distributed-storage status.
public record UploadStatusResponse(

        UUID uploadId,

        UUID objectId,

        UploadStatus status,

        long totalBytes,

        long receivedBytes,

        int totalParts,

        int receivedParts,

        int distributedParts,

        int requiredReplicas,

        List<ChunkProgressResponse> chunks

) {
}
