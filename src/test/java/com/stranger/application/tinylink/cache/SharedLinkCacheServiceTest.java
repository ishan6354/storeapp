package com.stranger.application.tinylink.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


/**
 * Tests the Redis caching functionality used by TinyLink.
 *
 * StringRedisTemplate and HashOperations are mocked.
 *
 * These tests verify:
 *
 * 1. Cache retrieval.
 * 2. Cache misses.
 * 3. Redis connection failures.
 * 4. Cache entry validation.
 * 5. Cache writes.
 * 6. TTL calculation.
 * 7. Expiration handling.
 * 8. Cache eviction.
 *
 * Actual Redis server connectivity is tested separately through
 * integration tests.
 */
@ExtendWith(MockitoExtension.class)
class SharedLinkCacheServiceTest {

    // Mock the existing Redis template.
    @Mock
    private StringRedisTemplate redisTemplate;

    // Mock the Redis hash operations performed by the service.
    @Mock
    private HashOperations<String, Object, Object> hashOperations;


    // Service being tested.
    private SharedLinkCacheService cacheService;


    // Use a consistent object ID throughout the tests.
    private final UUID objectId = UUID.randomUUID();


    // Redis key prefix used by SharedLinkCacheService.
    private static final String KEY_PREFIX =
            "storeapp:shared-link:";


    private static final long DEFAULT_TTL_SECONDS = 5;


    @BeforeEach
    void setUp() {

        // Create the cache service with the mocked Redis template.
        cacheService = new SharedLinkCacheService(redisTemplate);

        // Configure the default cache TTL.
        ReflectionTestUtils.setField(
                cacheService,
                "ttlSeconds",
                DEFAULT_TTL_SECONDS
        );

        /*
         * Configure Redis hash operations.
         *
         * lenient() prevents Mockito from reporting unnecessary
         * stubbing in tests that only perform Redis deletion.
         */
        lenient().when(redisTemplate.opsForHash())
                .thenReturn(hashOperations);
    }


    // ============================================================
    // 1. SUCCESSFUL CACHE RETRIEVAL
    // ============================================================

    @Test
    void shouldRetrieveCachedSharingLink() {

        String shortCode = "abc123";

        String redisKey = KEY_PREFIX + shortCode;


        // Simulate an entry stored in Redis.
        Map<Object, Object> cachedFields = Map.of(
                "objectId", objectId.toString(),
                "expiresAt", ""
        );


        when(hashOperations.entries(redisKey))
                .thenReturn(cachedFields);


        Optional<SharedLinkCacheEntry> result =
                cacheService.get(shortCode);


        // Verify that a cached entry was returned.
        assertTrue(result.isPresent());

        assertEquals(
                objectId,
                result.get().objectId()
        );

        // Empty expiration string represents no expiration.
        assertNull(result.get().expiresAt());


        // Verify that Redis was queried using the correct key.
        verify(hashOperations).entries(redisKey);

    }


    // ============================================================
    // 2. CACHE MISS
    // ============================================================

    @Test
    void shouldReturnEmptyWhenCacheEntryDoesNotExist() {

        String shortCode = "missing123";

        String redisKey = KEY_PREFIX + shortCode;


        // Redis returns an empty hash.
        when(hashOperations.entries(redisKey))
                .thenReturn(Map.of());


        Optional<SharedLinkCacheEntry> result =
                cacheService.get(shortCode);


        assertTrue(result.isEmpty());


        // Verify that the Redis lookup was performed.
        verify(hashOperations).entries(redisKey);
    }


    // ============================================================
    // 3. REDIS CONNECTION FAILURE DURING RETRIEVAL
    // ============================================================

    @Test
    void shouldReturnEmptyWhenRedisIsUnavailableDuringRetrieval() {

        String shortCode = "redisFailure123";

        String redisKey = KEY_PREFIX + shortCode;


        // Simulate Redis being unavailable.
        when(hashOperations.entries(redisKey))
                .thenThrow(
                        new DataAccessResourceFailureException(
                                "Redis connection unavailable."
                        )
                );


        /*
         * The cache service must not propagate the Redis exception.
         *
         * An empty Optional behaves like a cache miss.
         * SharedLinkService can subsequently query PostgreSQL.
         */
        Optional<SharedLinkCacheEntry> result =
                assertDoesNotThrow(
                        () -> cacheService.get(shortCode)
                );


        assertTrue(result.isEmpty());


        verify(hashOperations).entries(redisKey);
    }


    // ============================================================
    // 4. INVALID CACHE ENTRY
    // ============================================================

    @Test
    void shouldEvictMalformedCacheEntry() {

        String shortCode = "malformed123";

        String redisKey = KEY_PREFIX + shortCode;


        // Simulate corrupted cached information.
        Map<Object, Object> cachedFields = Map.of(
                "objectId", "this-is-not-a-valid-uuid",
                "expiresAt", ""
        );


        when(hashOperations.entries(redisKey))
                .thenReturn(cachedFields);


        Optional<SharedLinkCacheEntry> result =
                assertDoesNotThrow(
                        () -> cacheService.get(shortCode)
                );


        // Corrupted information must not be returned.
        assertTrue(result.isEmpty());


        // The corrupted entry should be removed from Redis.
        verify(redisTemplate).delete(redisKey);
    }


    // ============================================================
    // 5. CACHE ENTRY WITH EXPIRATION
    // ============================================================

    @Test
    void shouldRetrieveCachedExpirationTimestamp() {

        String shortCode = "expiring123";

        String redisKey = KEY_PREFIX + shortCode;

        Instant expiresAt = Instant.parse(
                "2027-01-01T00:00:00Z"
        );


        Map<Object, Object> cachedFields = Map.of(
                "objectId", objectId.toString(),
                "expiresAt", expiresAt.toString()
        );


        when(hashOperations.entries(redisKey))
                .thenReturn(cachedFields);


        Optional<SharedLinkCacheEntry> result =
                cacheService.get(shortCode);


        assertTrue(result.isPresent());

        assertEquals(
                objectId,
                result.get().objectId()
        );

        assertEquals(
                expiresAt,
                result.get().expiresAt()
        );
    }


    // ============================================================
// 6. SUCCESSFUL CACHE WRITE
// ============================================================

    @Test
    void shouldCacheSharingLinkWithConfiguredTtl() {

        String shortCode = "newLink123";

        String redisKey = KEY_PREFIX + shortCode;

        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        objectId,
                        null
                );

        // Store the sharing-link entry using the atomic Lua script.
        cacheService.put(shortCode, entry);

        /*
         * Capture the arguments passed to Redis.
         *
         * The Lua script receives:
         *
         * ARGV[1] = Object ID
         * ARGV[2] = Expiration timestamp
         * ARGV[3] = TTL in milliseconds
         */
        ArgumentCaptor<Object[]> argsCaptor =
                ArgumentCaptor.forClass(Object[].class);

        verify(redisTemplate).execute(
                ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of(redisKey)),
                argsCaptor.capture()
        );

        Object[] scriptArguments = argsCaptor.getValue();

        assertEquals(3, scriptArguments.length);

        assertEquals(
                objectId.toString(),
                scriptArguments[0]
        );

        assertEquals(
                "",
                scriptArguments[1]
        );

        // Five seconds converted into milliseconds.
        assertEquals(
                "5000",
                scriptArguments[2]
        );
    }


    // ============================================================
// 7. CACHE TTL MUST NOT EXCEED LINK EXPIRATION
// ============================================================

    @Test
    void shouldLimitCacheTtlToRemainingLinkLifetime() {

        String shortCode = "shortExpiry123";

        String redisKey = KEY_PREFIX + shortCode;

        /*
         * Configured Redis TTL: 5 seconds.
         *
         * Link expiration: approximately 2 seconds.
         *
         * Therefore, Redis TTL must be approximately 2 seconds,
         * not the configured 5 seconds.
         */
        Instant expiresAt = Instant.now().plusSeconds(2);

        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        objectId,
                        expiresAt
                );

        cacheService.put(shortCode, entry);

        // Capture the arguments passed to the Lua script.
        ArgumentCaptor<Object[]> argsCaptor =
                ArgumentCaptor.forClass(Object[].class);

        verify(redisTemplate).execute(
                ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of(redisKey)),
                argsCaptor.capture()
        );

        Object[] scriptArguments = argsCaptor.getValue();

        // Verify the object ID.
        assertEquals(
                objectId.toString(),
                scriptArguments[0]
        );

        // Verify the expiration timestamp.
        assertEquals(
                expiresAt.toString(),
                scriptArguments[1]
        );

        // Extract the actual TTL passed to Redis.
        long actualTtlMillis =
                Long.parseLong(scriptArguments[2].toString());

        // TTL must be positive.
        assertTrue(actualTtlMillis > 0);

        // TTL must not exceed the remaining two-second lifetime.
        assertTrue(actualTtlMillis <= 2000);
    }


    // ============================================================
    // 8. DO NOT CACHE AN ALREADY EXPIRED LINK
    // ============================================================

    @Test
    void shouldNotCacheAlreadyExpiredLink() {

        String shortCode = "alreadyExpired123";


        // Create an entry whose expiration time is in the past.
        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        objectId,
                        Instant.now().minusSeconds(60)
                );


        cacheService.put(shortCode, entry);


        // No Redis operations should occur.
        verifyNoInteractions(redisTemplate, hashOperations);
    }


    // ============================================================
    // 9. DISABLE CACHING WHEN TTL IS ZERO
    // ============================================================

    @Test
    void shouldNotCacheWhenTtlIsZero() {

        String shortCode = "disabledCache123";


        // Configure zero TTL to disable caching.
        ReflectionTestUtils.setField(
                cacheService,
                "ttlSeconds",
                0L
        );


        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        objectId,
                        null
                );


        cacheService.put(shortCode, entry);


        // Redis should not be accessed when caching is disabled.
        verifyNoInteractions(redisTemplate, hashOperations);
    }



    // ============================================================
// 10. REDIS FAILURE DURING CACHE WRITE
// ============================================================

    @Test
    void shouldNotPropagateRedisFailureDuringCacheWrite() {

        String shortCode = "writeFailure123";

        String redisKey = KEY_PREFIX + shortCode;

        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        objectId,
                        null
                );

        /*
         * Simulate Redis failing while executing the Lua script.
         *
         * This represents a Redis connection or execution failure.
         */
        doThrow(
                new DataAccessResourceFailureException(
                        "Redis write failed."
                )
        ).when(redisTemplate).execute(
                ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of(redisKey)),
                any(Object[].class)
        );

        /*
         * The cache service should handle this exception.
         *
         * The caller should still be able to use the PostgreSQL result.
         */
        assertDoesNotThrow(
                () -> cacheService.put(shortCode, entry)
        );

        // Verify that the atomic Redis operation was attempted.
        verify(redisTemplate).execute(
                ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of(redisKey)),
                any(Object[].class)
        );
    }


    // ============================================================
    // 11. SUCCESSFUL CACHE EVICTION
    // ============================================================

    @Test
    void shouldEvictCachedSharingLink() {

        String shortCode = "revoke123";

        String redisKey = KEY_PREFIX + shortCode;


        cacheService.evict(shortCode);


        // Verify that the correct Redis key was deleted.
        verify(redisTemplate).delete(redisKey);
    }


    // ============================================================
    // 12. REDIS FAILURE DURING CACHE EVICTION
    // ============================================================

    @Test
    void shouldNotPropagateRedisFailureDuringEviction() {

        String shortCode = "revokeFailure123";

        String redisKey = KEY_PREFIX + shortCode;


        // Simulate Redis being unavailable during deletion.
        doThrow(
                new DataAccessResourceFailureException(
                        "Redis deletion failed."
                )
        ).when(redisTemplate).delete(redisKey);


        /*
         * Eviction failures must not propagate to the caller.
         *
         * PostgreSQL already contains the authoritative revocation.
         * The existing TTL limits how long stale data may remain.
         */
        assertDoesNotThrow(
                () -> cacheService.evict(shortCode)
        );


        verify(redisTemplate).delete(redisKey);
    }
}