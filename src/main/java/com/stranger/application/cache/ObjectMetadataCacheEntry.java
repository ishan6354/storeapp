package com.stranger.application.cache;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;

import java.time.Instant;
import java.util.UUID;

// Represents the object metadata we want to cache in Redis.
//
// This is deliberately a separate record rather than caching
// the JPA entity itself.
public record ObjectMetadataCacheEntry(

        UUID id,

        UUID ownerId,

        String originalFilename,

        String contentType,

        long sizeBytes,

        String checksumSha256,

        ObjectStatus status,

        StorageMode storageMode,

        Instant createdAt,

        Instant updatedAt

) {

    // Convert the existing JPA entity into a cache-friendly record.
    public static ObjectMetadataCacheEntry from(StoredObject object) {

        return new ObjectMetadataCacheEntry(
                object.getId(),
                object.getOwnerId(),
                object.getOriginalFilename(),
                object.getContentType(),
                object.getSizeBytes(),
                object.getChecksumSha256(),
                object.getStatus(),
                object.getStorageMode(),
                object.getCreatedAt(),
                object.getUpdatedAt()
        );
    }
}
