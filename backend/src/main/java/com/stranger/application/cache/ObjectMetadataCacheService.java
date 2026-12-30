package com.stranger.application.cache;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ObjectMetadataCacheService {

    private static final Logger log =
            LoggerFactory.getLogger(ObjectMetadataCacheService.class);

    private static final String KEY_PREFIX =
            "storeapp:object-metadata:";

    private final StringRedisTemplate redisTemplate;

    @Value("${storeapp.cache.object-metadata-ttl-seconds:30}")
    private long ttlSeconds;


    public Optional<ObjectMetadataCacheEntry> get(UUID objectId) {

        // Construct the Redis key for this object.
        String key = getKey(objectId);

        try {

            // Retrieve all fields from the object's Redis hash.
            // Retrieve hash entries using the generic types exposed by Spring Data Redis.
            Map<Object, Object> cachedFields =
                    redisTemplate.opsForHash().entries(key);

// Convert the Redis hash into a strongly typed string map.
            Map<String, String> fields = new HashMap<>();

            cachedFields.forEach((field, value) -> {

                // StringRedisTemplate should return string keys and values.
                // Treat unexpected types as invalid cached data.
                if (!(field instanceof String) || !(value instanceof String)) {
                    throw new IllegalStateException(
                            "Redis object metadata contains non-string fields."
                    );
                }

                fields.put((String) field, (String) value);
            });

            // No entry means a cache miss.
            if (fields.isEmpty()) {
                return Optional.empty();
            }

            // Convert the cached string values back into typed Java values.
            return Optional.of(new ObjectMetadataCacheEntry(
                    UUID.fromString(fields.get("id")),
                    parseOwnerId(fields.get("ownerId")),
                    fields.get("originalFilename"),
                    emptyToNull(fields.get("contentType")),
                    Long.parseLong(fields.get("sizeBytes")),
                    emptyToNull(fields.get("checksumSha256")),
                    ObjectStatus.valueOf(fields.get("status")),
                    StorageMode.valueOf(fields.get("storageMode")),
                    Instant.parse(fields.get("createdAt")),
                    Instant.parse(fields.get("updatedAt"))
            ));

        } catch (DataAccessException exception) {

            // Redis is a cache, not our source of truth.
            // A Redis outage should not prevent PostgreSQL lookups.
            log.warn(
                    "Unable to retrieve object {} from Redis.",
                    objectId,
                    exception
            );

            return Optional.empty();

        } catch (RuntimeException exception) {

            // Invalid cached data should be treated as a cache miss.
            log.warn(
                    "Invalid cached metadata for object {}.",
                    objectId,
                    exception
            );

            evict(objectId);

            return Optional.empty();
        }
    }


    public void put(ObjectMetadataCacheEntry entry) {

        String key = getKey(entry.id());

        try {

            // Redis hashes allow us to store individual metadata fields.
            Map<String, String> fields = new HashMap<>();

            fields.put("id", entry.id().toString());

            fields.put(
                    "ownerId",
                    entry.ownerId() == null ? "" : entry.ownerId().toString()
            );

            fields.put(
                    "originalFilename",
                    entry.originalFilename()
            );

            fields.put(
                    "contentType",
                    nullToEmpty(entry.contentType())
            );

            fields.put(
                    "sizeBytes",
                    Long.toString(entry.sizeBytes())
            );

            fields.put(
                    "checksumSha256",
                    nullToEmpty(entry.checksumSha256())
            );

            fields.put(
                    "status",
                    entry.status().name()
            );

            fields.put(
                    "storageMode",
                    entry.storageMode().name()
            );

            fields.put(
                    "createdAt",
                    entry.createdAt().toString()
            );

            fields.put(
                    "updatedAt",
                    entry.updatedAt().toString()
            );

            // Store the metadata as one Redis hash.
            redisTemplate.opsForHash().putAll(key, fields);

            // Give the cache entry a finite lifetime.
            redisTemplate.expire(
                    key,
                    Duration.ofSeconds(ttlSeconds)
            );

        } catch (DataAccessException exception) {

            // Cache failures must not prevent successful database operations.
            log.warn(
                    "Unable to cache metadata for object {}.",
                    entry.id(),
                    exception
            );
        }
    }


    public void evict(UUID objectId) {

        try {

            // Remove potentially outdated metadata.
            redisTemplate.delete(getKey(objectId));

        } catch (DataAccessException exception) {

            log.warn(
                    "Unable to evict object {} from Redis.",
                    objectId,
                    exception
            );
        }
    }

    // Convert a cached owner UUID into its Java representation.
// Older cache entries may not contain ownerId.
    private UUID parseOwnerId(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }

        return UUID.fromString(value);
    }


    private String getKey(UUID objectId) {

        return KEY_PREFIX + objectId;
    }


    private String nullToEmpty(String value) {

        return value == null ? "" : value;
    }


    private String emptyToNull(String value) {

        return value == null || value.isEmpty() ? null : value;
    }
}
