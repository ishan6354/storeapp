package com.stranger.application.api.dto.response;

import com.stranger.application.cache.ObjectMetadataCacheEntry;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import java.time.Instant;
import java.util.UUID;

public record ObjectResponse(
        UUID id,
        String originalFilename,
        String contentType,
        long sizeBytes,
        String checksumSha256,
        ObjectStatus status,
        Instant createdAt
) {

    public static ObjectResponse from(StoredObject object) {

        return new ObjectResponse(
                object.getId(),
                object.getOriginalFilename(),
                object.getContentType(),
                object.getSizeBytes(),
                object.getChecksumSha256(),
                object.getStatus(),
                object.getCreatedAt()
        );
    }
    public static ObjectResponse from(ObjectMetadataCacheEntry entry) {

        return new ObjectResponse(
                entry.id(),
                entry.originalFilename(),
                entry.contentType(),
                entry.sizeBytes(),
                entry.checksumSha256(),
                entry.status(),
                entry.createdAt()
        );
    }
}