package com.stranger.application.tinylink.cache;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

import java.util.*;

/**
 * Handles Redis caching for TinyLink public sharing-link resolution.
 *
 * Redis stores a lightweight mapping:
 *
 * shortCode -> objectId + expiresAt
 *
 * PostgreSQL remains the authoritative source of sharing-link data.
 *
 * Redis failures must never prevent normal PostgreSQL lookups.
 */
@Service
@RequiredArgsConstructor
public class SharedLinkCacheService {

    private static final Logger log =
            LoggerFactory.getLogger(SharedLinkCacheService.class);

    /*
     * All TinyLink resolution keys use this prefix.
     *
     * Example:
     *
     * storeapp:shared-link:aB3xK9pQ2z
     */
    private static final String KEY_PREFIX =
            "storeapp:shared-link:";

    // Existing Redis infrastructure.
    private final StringRedisTemplate redisTemplate;

    /*
     * Maximum lifetime of a cached sharing-link entry.
     *
     * A short TTL limits stale authorization data if cache
     * invalidation cannot be completed.
     */
    @Value("${storeapp.cache.shared-link-ttl-seconds:5}")
    private long ttlSeconds;


    /**
     * Atomically stores the sharing-link data and assigns its TTL.
     *
     * HSET stores the hash fields.
     * PEXPIRE assigns the expiration in milliseconds.
     *
     * Redis executes the complete Lua script atomically.
     */
    private static final DefaultRedisScript<Long> CACHE_ENTRY_SCRIPT =
            new DefaultRedisScript<>(
                    "redis.call('HSET', KEYS[1], " +
                            "'objectId', ARGV[1], " +
                            "'expiresAt', ARGV[2]); " +
                            "redis.call('PEXPIRE', KEYS[1], ARGV[3]); " +
                            "return 1;",
                    Long.class
            );


    /**
     * Retrieves a cached sharing-link entry.
     *
     * @param shortCode public short code
     * @return cached entry, or empty when the key does not exist
     *         or Redis cannot be reached
     */
    public Optional<SharedLinkCacheEntry> get(String shortCode) {

        String key = getKey(shortCode);

        try {

            // Retrieve all fields stored in the Redis hash.
            Map<Object, Object> cachedFields =
                    redisTemplate.opsForHash().entries(key);

            // An empty hash means that the cache does not contain this code.
            if (cachedFields.isEmpty()) {
                return Optional.empty();
            }

            /*
             * Read the object ID stored in Redis.
             *
             * Redis must return strings because we use StringRedisTemplate.
             */
            Object objectIdValue = cachedFields.get("objectId");

            Object expiresAtValue = cachedFields.get("expiresAt");

            // Treat incomplete or unexpected cache data as invalid.
            if (!(objectIdValue instanceof String)
                    || !(expiresAtValue instanceof String)) {

                throw new IllegalStateException(
                        "Invalid TinyLink cache entry."
                );
            }

            String objectIdString = (String) objectIdValue;

            String expiresAtString = (String) expiresAtValue;

            // Convert the cached strings into their Java types.
            UUID objectId = UUID.fromString(objectIdString);

            Instant expiresAt = expiresAtString.isBlank()
                    ? null
                    : Instant.parse(expiresAtString);

            return Optional.of(
                    new SharedLinkCacheEntry(
                            objectId,
                            expiresAt
                    )
            );

        } catch (DataAccessException exception) {

            /*
             * Redis is an optimization, not the source of truth.
             *
             * A Redis outage should behave like a cache miss.
             * SharedLinkService will subsequently query PostgreSQL.
             */
            log.warn(
                    "Unable to retrieve TinyLink entry for code {} from Redis.",
                    shortCode,
                    exception
            );

            return Optional.empty();

        } catch (RuntimeException exception) {

            // Invalid cached information must never be trusted.
            log.warn(
                    "Invalid TinyLink cache entry for code {}.",
                    shortCode,
                    exception
            );

            // Remove the corrupted entry before falling back to PostgreSQL.
            evict(shortCode);

            return Optional.empty();
        }
    }


    /**
     * Stores a sharing-link resolution in Redis.
     *
     * The cache lifetime is capped by both:
     *
     * 1. The configured cache TTL.
     * 2. The remaining time until the link expires.
     *
     * @param shortCode public short code
     * @param entry information needed to resolve the object
     */

    /**
     * Stores a sharing-link resolution in Redis.
     *
     * The cache lifetime is capped by both:
     *
     * 1. The configured cache TTL.
     * 2. The remaining time until the link expires.
     *
     * Hash storage and TTL assignment happen atomically using Lua.
     *
     * @param shortCode public short code
     * @param entry information needed to resolve the object
     */
    public void put(
            String shortCode,
            SharedLinkCacheEntry entry
    ) {

        // Do not cache entries when caching is disabled.
        if (ttlSeconds <= 0) {
            return;
        }

        String key = getKey(shortCode);

        try {

            // Start with the configured maximum cache lifetime.
            Duration cacheTtl = Duration.ofSeconds(ttlSeconds);

            /*
             * Do not allow cached data to outlive the actual sharing link.
             *
             * Example:
             *
             * Configured TTL: 5 seconds.
             * Link expires in: 2 seconds.
             * Actual Redis TTL: 2 seconds.
             */
            if (entry.expiresAt() != null) {

                Duration remainingLifetime = Duration.between(
                        Instant.now(),
                        entry.expiresAt()
                );

                // Do not cache an already-expired entry.
                if (remainingLifetime.isZero()
                        || remainingLifetime.isNegative()) {

                    return;
                }

                // Use whichever lifetime is shorter.
                if (remainingLifetime.compareTo(cacheTtl) < 0) {

                    cacheTtl = remainingLifetime;
                }
            }

            // Redis PEXPIRE uses milliseconds.
            long ttlMillis = cacheTtl.toMillis();

            // Avoid creating an entry with a zero-millisecond TTL.
            if (ttlMillis <= 0) {
                return;
            }

            /*
             * Execute the Lua script atomically.
             *
             * KEYS[1] = Redis key
             * ARGV[1] = Object ID
             * ARGV[2] = Expiration timestamp
             * ARGV[3] = Cache TTL in milliseconds
             */
            redisTemplate.execute(
                    CACHE_ENTRY_SCRIPT,
                    List.of(key),
                    entry.objectId().toString(),
                    entry.expiresAt() == null
                            ? ""
                            : entry.expiresAt().toString(),
                    Long.toString(ttlMillis)
            );

        } catch (DataAccessException exception) {

            /*
             * A cache write failure must not prevent a successful
             * PostgreSQL lookup or public download.
             */
            log.warn(
                    "Unable to cache TinyLink entry for code {}.",
                    shortCode,
                    exception
            );
        }
    }


    /**
     * Removes a sharing-link entry from Redis.
     *
     * This is called when a sharing link is revoked.
     *
     * @param shortCode code whose cache entry must be removed
     */
    public void evict(String shortCode) {

        try {

            // Delete the cached mapping.
            redisTemplate.delete(getKey(shortCode));

        } catch (DataAccessException exception) {

            /*
             * The database revocation remains authoritative.
             *
             * If Redis is unavailable, the existing short TTL
             * bounds how long stale cached data can remain.
             */
            log.warn(
                    "Unable to evict TinyLink cache entry for code {}.",
                    shortCode,
                    exception
            );
        }
    }


    /**
     * Builds the Redis key for a sharing code.
     */
    private String getKey(String shortCode) {

        return KEY_PREFIX + shortCode;
    }
}