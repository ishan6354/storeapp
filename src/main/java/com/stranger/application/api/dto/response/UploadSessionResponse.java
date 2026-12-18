package com.stranger.application.api.dto.response;

import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record UploadSessionResponse(
        UUID uploadId,
        UUID objectId,
        long chunkSize,
        int totalParts,
        UploadStatus status,
        long uploadedPartCount,
        List<Integer> uploadedPartNumbers,
        Instant expiresAt
) {

    public static UploadSessionResponse from(
            UploadSession session,
            List<Integer> uploadedPartNumbers
    ) {

        return new UploadSessionResponse(
                session.getId(),
                session.getObjectId(),
                session.getChunkSize(),
                session.getTotalParts(),
                session.getStatus(),
                uploadedPartNumbers.size(),
                List.copyOf(uploadedPartNumbers),
                session.getExpiresAt()
        );
    }
}
