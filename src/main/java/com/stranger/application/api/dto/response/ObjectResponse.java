package com.stranger.application.api.dto.response;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import java.time.Instant;
import java.util.UUID;

public record ObjectResponse(
        UUID id,
        String originalFilename,
        String contentType,
        long sizeBytes,
        ObjectStatus status,
        Instant createdAt
) {

    public static ObjectResponse from(StoredObject object) {

        return new ObjectResponse(
                object.getId(),
                object.getOriginalFilename(),
                object.getContentType(),
                object.getSizeBytes(),
                object.getStatus(),
                object.getCreatedAt()
        );
    }
}