package com.stranger.application.tinylink.cache;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;


/**
 * Integration tests for TinyLink's Redis cache.
 *
 * Unlike SharedLinkCacheServiceTest, which mocks Redis,
 * this class communicates with an actual Redis server.
 *
 * Redis connection:
 *
 * localhost:6380
 *
 * These tests verify:
 *
 * 1. Actual Redis hash storage and retrieval.
 * 2. Cache misses.
 * 3. Actual Redis TTL.
 * 4. TTL limited by link expiration.
 * 5. Expired links are not cached.
 * 6. Actual Redis key deletion.
 * 7. Corrupted cache entries are removed.
 */
@EnabledIfSystemProperty(
        named = "storeapp.redis.integration",
        matches = "true"
)
class SharedLinkCacheServiceRedisIT {

    private static final String REDIS_HOST = "localhost";

    private static final int REDIS_PORT = 6380;

    private static final String KEY_PREFIX =
            "storeapp:shared-link:";

    private static final long DEFAULT_TTL_SECONDS = 5;


    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redisTemplate;

    private SharedLinkCacheService cacheService;


    // Keep track of keys created by this test class.
    private final Set<String> testKeys = new HashSet<>();


    @BeforeEach
    void setUp() {

        // Configure the existing local Redis server.
        RedisStandaloneConfiguration configuration =
                new RedisStandaloneConfiguration(
                        REDIS_HOST,
                        REDIS_PORT
                );

        // Create an independent Redis connection factory.
        connectionFactory = new LettuceConnectionFactory(configuration);

        connectionFactory.afterPropertiesSet();
        connectionFactory.start();

        // Create the actual Redis template.
        redisTemplate = new StringRedisTemplate(connectionFactory);

        redisTemplate.afterPropertiesSet();

        // Construct the real cache service.
        cacheService = new SharedLinkCacheService(redisTemplate);

        // Configure the same five-second TTL used by StoreApp.
        ReflectionTestUtils.setField(
                cacheService,
                "ttlSeconds",
                DEFAULT_TTL_SECONDS
        );
    }


    // ============================================================
    // 1. STORE AND RETRIEVE A SHARING LINK
    // ============================================================

    @Test
    void shouldStoreAndRetrieveSharingLinkFromRedis() {

        String shortCode = newShortCode();

        SharedLinkCacheEntry expectedEntry =
                new SharedLinkCacheEntry(
                        UUID.randomUUID(),
                        null
                );


        // Store the sharing-link information in actual Redis.
        cacheService.put(shortCode, expectedEntry);


        // Retrieve the same information from actual Redis.
        Optional<SharedLinkCacheEntry> result =
                cacheService.get(shortCode);


        assertTrue(result.isPresent());

        assertEquals(
                expectedEntry,
                result.get()
        );


        // Verify that Redis actually contains the key.
        assertTrue(
                Boolean.TRUE.equals(
                        redisTemplate.hasKey(getRedisKey(shortCode))
                )
        );
    }


    // ============================================================
    // 2. RETURN EMPTY FOR A CACHE MISS
    // ============================================================

    @Test
    void shouldReturnEmptyWhenRedisKeyDoesNotExist() {

        String shortCode = newShortCode();


        Optional<SharedLinkCacheEntry> result =
                cacheService.get(shortCode);


        assertTrue(result.isEmpty());


        // The Redis key should not exist.
        assertFalse(
                Boolean.TRUE.equals(
                        redisTemplate.hasKey(getRedisKey(shortCode))
                )
        );
    }


    // ============================================================
    // 3. VERIFY THE CONFIGURED REDIS TTL
    // ============================================================

    @Test
    void shouldApplyConfiguredCacheTtl() {

        String shortCode = newShortCode();

        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        UUID.randomUUID(),
                        null
                );


        // Store an entry without an expiration timestamp.
        cacheService.put(shortCode, entry);


        // Ask Redis for the actual remaining lifetime.
        Long remainingTtl = redisTemplate.getExpire(
                getRedisKey(shortCode),
                TimeUnit.MILLISECONDS
        );


        assertNotNull(remainingTtl);

        // The TTL must be positive.
        assertTrue(remainingTtl > 0);

        // It must not exceed the configured five seconds.
        assertTrue(
                remainingTtl <= Duration.ofSeconds(5).toMillis()
        );
    }


    // ============================================================
    // 4. LIMIT REDIS TTL TO LINK EXPIRATION
    // ============================================================

    @Test
    void shouldLimitRedisTtlToRemainingLinkLifetime() {

        String shortCode = newShortCode();

        UUID objectId = UUID.randomUUID();

        /*
         * Configured cache TTL: 5 seconds.
         *
         * Link expiration: approximately 2 seconds.
         *
         * Redis must not keep the cached entry beyond the
         * sharing link's actual expiration.
         */
        Instant expiresAt = Instant.now().plusSeconds(2);

        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        objectId,
                        expiresAt
                );


        cacheService.put(shortCode, entry);


        // Retrieve the actual TTL assigned by Redis.
        Long remainingTtl = redisTemplate.getExpire(
                getRedisKey(shortCode),
                TimeUnit.MILLISECONDS
        );


        assertNotNull(remainingTtl);

        // TTL must remain positive.
        assertTrue(remainingTtl > 0);

        // It must not exceed two seconds.
        assertTrue(
                remainingTtl <= Duration.ofSeconds(2).toMillis()
        );


        // The cached entry must contain the original expiration.
        Optional<SharedLinkCacheEntry> result =
                cacheService.get(shortCode);

        assertTrue(result.isPresent());

        assertEquals(expiresAt, result.get().expiresAt());
    }


    // ============================================================
    // 5. DO NOT STORE AN ALREADY EXPIRED LINK
    // ============================================================

    @Test
    void shouldNotStoreAlreadyExpiredSharingLink() {

        String shortCode = newShortCode();

        SharedLinkCacheEntry expiredEntry =
                new SharedLinkCacheEntry(
                        UUID.randomUUID(),
                        Instant.now().minusSeconds(60)
                );


        // Attempt to cache an already-expired link.
        cacheService.put(shortCode, expiredEntry);


        // Redis must not contain the entry.
        assertFalse(
                Boolean.TRUE.equals(
                        redisTemplate.hasKey(getRedisKey(shortCode))
                )
        );
    }


    // ============================================================
    // 6. EVICT A CACHED SHARING LINK
    // ============================================================

    @Test
    void shouldDeleteCachedSharingLinkFromRedis() {

        String shortCode = newShortCode();

        SharedLinkCacheEntry entry =
                new SharedLinkCacheEntry(
                        UUID.randomUUID(),
                        null
                );


        // First populate Redis.
        cacheService.put(shortCode, entry);


        assertTrue(
                Boolean.TRUE.equals(
                        redisTemplate.hasKey(getRedisKey(shortCode))
                )
        );


        // Now evict the entry.
        cacheService.evict(shortCode);


        // Verify that the actual Redis key was deleted.
        assertFalse(
                Boolean.TRUE.equals(
                        redisTemplate.hasKey(getRedisKey(shortCode))
                )
        );
    }


    // ============================================================
    // 7. REMOVE A CORRUPTED CACHE ENTRY
    // ============================================================

    @Test
    void shouldRemoveMalformedCacheEntryFromRedis() {

        String shortCode = newShortCode();

        String redisKey = getRedisKey(shortCode);


        /*
         * Manually insert invalid data.
         *
         * The object ID is not a valid UUID.
         */
        redisTemplate.opsForHash().putAll(
                redisKey,
                java.util.Map.of(
                        "objectId", "invalid-uuid",
                        "expiresAt", ""
                )
        );


        // Confirm that the corrupted entry exists.
        assertTrue(
                Boolean.TRUE.equals(redisTemplate.hasKey(redisKey))
        );


        // The cache service must reject the malformed entry.
        Optional<SharedLinkCacheEntry> result =
                cacheService.get(shortCode);


        assertTrue(result.isEmpty());


        // The corrupted Redis key must be removed.
        assertFalse(
                Boolean.TRUE.equals(redisTemplate.hasKey(redisKey))
        );
    }


    // ============================================================
    // HELPER METHODS
    // ============================================================

    /**
     * Generates a unique short code for each integration test.
     *
     * The generated key is registered so it can be removed
     * during test cleanup.
     */
    private String newShortCode() {

        String shortCode = "redis-it-" + UUID.randomUUID();

        testKeys.add(getRedisKey(shortCode));

        return shortCode;
    }


    /**
     * Builds the Redis key used by SharedLinkCacheService.
     */
    private String getRedisKey(String shortCode) {

        return KEY_PREFIX + shortCode;
    }


    // ============================================================
    // CLEANUP
    // ============================================================

    @AfterEach
    void tearDown() {

        // Delete only the keys created by this test class.
        if (redisTemplate != null && !testKeys.isEmpty()) {

            redisTemplate.delete(testKeys);
        }

        // Release the Redis connection factory.
        if (connectionFactory != null) {

            connectionFactory.stop();

            connectionFactory.destroy();
        }
    }
}