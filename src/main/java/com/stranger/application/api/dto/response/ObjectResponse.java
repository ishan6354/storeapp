package com.stranger.application.api.dto.response;

// Cached metadata representation.
import com.stranger.application.cache.ObjectMetadataCacheEntry;

// Object lifecycle status.
import com.stranger.application.domain.ObjectStatus;

// Database entity representing a stored object.
import com.stranger.application.domain.StoredObject;

import java.time.Instant;
import java.util.UUID;


/**
 * Represents the public API response containing object metadata.
 *
 * WHY THIS CLASS EXISTS
 *
 * StoreApp has multiple internal representations of object metadata.
 *
 * For example:
 *
 * - StoredObject: the database entity.
 * - ObjectMetadataCacheEntry: the Redis cache representation.
 *
 * However, API clients should receive a consistent response
 * regardless of where the metadata was retrieved from.
 *
 * ObjectResponse provides that common representation.
 *
 *
 * RESPONSE INFORMATION
 *
 * The response contains:
 *
 * - Object ID.
 * - Original filename.
 * - Content type.
 * - Object size.
 * - SHA-256 checksum.
 * - Object lifecycle status.
 * - Creation timestamp.
 *
 *
 * FACTORY METHODS
 *
 * The two from() methods convert different internal representations
 * into the same API response.
 *
 * from(StoredObject):
 * Used when metadata comes from the database entity.
 *
 * from(ObjectMetadataCacheEntry):
 * Used when metadata comes from the Redis cache.
 *
 * Both methods create an identical response structure.
 *
 *
 * WHY THIS IS A RECORD
 *
 * This class only carries response data.
 *
 * Java automatically generates:
 *
 * - A constructor.
 * - An accessor for every component.
 * - equals().
 * - hashCode().
 * - toString().
 *
 * The record is immutable after construction.
 *
 * @param id unique identifier of the stored object
 * @param originalFilename original name of the uploaded file
 * @param contentType MIME type of the object
 * @param sizeBytes object size in bytes
 * @param checksumSha256 SHA-256 checksum used for integrity verification
 * @param status current lifecycle status of the object
 * @param createdAt time when the object was created
 */
public record ObjectResponse(

        // Unique ID used to identify and access this object.
        UUID id,

        // Original filename supplied during upload.
        String originalFilename,

        // MIME type, such as application/pdf or video/mp4.
        String contentType,

        // Total object size measured in bytes.
        long sizeBytes,

        // SHA-256 checksum calculated from the object's contents.
        String checksumSha256,

        // Current lifecycle status, such as ACTIVE or DELETING.
        ObjectStatus status,

        // Timestamp indicating when the object was created.
        Instant createdAt

) {


    // ============================================================
    // CONVERT DATABASE ENTITY INTO API RESPONSE
    // ============================================================

    /**
     * Creates an API response from a database entity.
     *
     * This method is used when ObjectService returns a StoredObject.
     *
     * Example:
     *
     * ObjectResponse response = ObjectResponse.from(storedObject);
     *
     * Each response component is copied from the corresponding
     * property of the database entity.
     *
     * The original entity is not modified.
     *
     * @param object database entity containing object metadata
     * @return API response representation of the object
     */
    public static ObjectResponse from(StoredObject object) {

        return new ObjectResponse(

                // Copy the object's unique identifier.
                object.getId(),

                // Copy the original uploaded filename.
                object.getOriginalFilename(),

                // Copy the stored MIME type.
                object.getContentType(),

                // Copy the object's size in bytes.
                object.getSizeBytes(),

                // Copy the object's SHA-256 checksum.
                object.getChecksumSha256(),

                // Copy the current lifecycle status.
                object.getStatus(),

                // Copy the object's creation timestamp.
                object.getCreatedAt()
        );
    }


    // ============================================================
    // CONVERT CACHED METADATA INTO API RESPONSE
    // ============================================================

    /**
     * Creates an API response from a Redis cache entry.
     *
     * This method is used when metadata is retrieved through
     * ObjectService's cache-aware lookup.
     *
     * Example:
     *
     * ObjectResponse response = ObjectResponse.from(cacheEntry);
     *
     * Although the source is different from the database entity,
     * the resulting API response has exactly the same structure.
     *
     * @param entry cached metadata representation of the object
     * @return API response representation of the object
     */
    public static ObjectResponse from(ObjectMetadataCacheEntry entry) {

        return new ObjectResponse(

                // Copy the object's unique identifier from the cache.
                entry.id(),

                // Copy the original filename.
                entry.originalFilename(),

                // Copy the MIME type.
                entry.contentType(),

                // Copy the object size in bytes.
                entry.sizeBytes(),

                // Copy the SHA-256 checksum.
                entry.checksumSha256(),

                // Copy the lifecycle status.
                entry.status(),

                // Copy the creation timestamp.
                entry.createdAt()
        );
    }
}