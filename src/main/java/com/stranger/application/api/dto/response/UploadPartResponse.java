package com.stranger.application.api.dto.response;

import com.stranger.application.domain.UploadPart;

import java.time.Instant;
import java.util.UUID;

public record UploadPartResponse(
        UUID uploadId,
        int partNumber,
        long sizeBytes,
        String checksumSha256,
        Instant createdAt
) {

    public static UploadPartResponse from(UploadPart part) {

        return new UploadPartResponse(
                part.getUploadId(),
                part.getPartNumber(),
                part.getSizeBytes(),
                part.getChecksumSha256(),
                part.getCreatedAt()
        );
    }
}