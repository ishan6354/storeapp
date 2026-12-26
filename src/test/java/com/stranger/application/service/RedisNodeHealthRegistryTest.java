package com.stranger.application.service;

import com.stranger.application.service.records.StorageNodeHealthState;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RedisNodeHealthRegistryTest {

    private static final long TTL_MILLIS = 30_000L;

    // Mock Redis so these tests don't require a running Redis server.
    @Mock
    private StringRedisTemplate redisTemplate;

    // Mock the Redis operations used to store and retrieve string values.
    @Mock
    private ValueOperations<String, String> valueOperations;

    // Use a real Jackson mapper to test actual JSON serialization.
    private JsonMapper jsonMapper;

    private RedisNodeHealthRegistry registry;


    @BeforeEach
    void setUp() {

        // Jackson 3 supports Java time types such as Instant.
        jsonMapper = JsonMapper.builder().build();

        // Create the registry with a 30-second health-record TTL.
        registry = new RedisNodeHealthRegistry(
                redisTemplate,
                jsonMapper,
                TTL_MILLIS
        );
    }
    // Configure the mocked Redis value operations when a test needs Redis.
    private void stubRedisOperations() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }


    @Test
    void saveShouldSerializeNodeHealthAndSetExpiration() {
        stubRedisOperations();

        // Create a storage-node health state.
        StorageNodeHealthState state = new StorageNodeHealthState(
                "storage-node-1",
                true,
                Instant.parse("2026-12-21T05:00:00Z"),
                "Node is healthy."
        );

        String expectedKey = "storeapp:node-health:storage-node-1";

        // Save the health state to Redis.
        registry.save(state);

        // Capture the JSON string passed to Redis.
        ArgumentCaptor<String> jsonCaptor =
                ArgumentCaptor.forClass(String.class);

        verify(valueOperations).set(
                eq(expectedKey),
                jsonCaptor.capture(),
                eq(Duration.ofMillis(TTL_MILLIS))
        );

        // Verify that the serialized JSON can be converted back into the record.
        StorageNodeHealthState deserialized = jsonMapper.readValue(
                jsonCaptor.getValue(),
                StorageNodeHealthState.class
        );

        assertEquals(state, deserialized);
    }


    @Test
    void findShouldDeserializeNodeHealthFromRedis() {
        stubRedisOperations();

        StorageNodeHealthState expectedState = new StorageNodeHealthState(
                "storage-node-1",
                true,
                Instant.parse("2026-12-21T05:00:00Z"),
                "Node is healthy."
        );

        String key = "storeapp:node-health:storage-node-1";

        // Convert the expected state into JSON.
        String json = jsonMapper.writeValueAsString(expectedState);

        // Simulate Redis returning the stored JSON.
        when(valueOperations.get(key)).thenReturn(json);

        // Retrieve the health state.
        Optional<StorageNodeHealthState> result =
                registry.find("storage-node-1");

        assertTrue(result.isPresent());

        // Verify that the JSON was reconstructed correctly.
        assertEquals(expectedState, result.orElseThrow());

        verify(valueOperations).get(key);
    }


    @Test
    void findShouldReturnEmptyWhenNodeDoesNotExist() {
        stubRedisOperations();

        String key = "storeapp:node-health:storage-node-1";

        // Redis returns null when the requested key doesn't exist.
        when(valueOperations.get(key)).thenReturn(null);

        Optional<StorageNodeHealthState> result =
                registry.find("storage-node-1");

        assertTrue(result.isEmpty());
    }


    @Test
    void findShouldThrowWhenCachedJsonIsInvalid() {
        stubRedisOperations();

        String key = "storeapp:node-health:storage-node-1";

        // Simulate malformed JSON stored in Redis.
        when(valueOperations.get(key)).thenReturn("{invalid-json");

        // The registry should wrap Jackson's parsing exception.
        assertThrows(
                IllegalStateException.class,
                () -> registry.find("storage-node-1")
        );
    }


    @Test
    void constructorShouldRejectNonPositiveTtl() {

        // A zero TTL is invalid.
        assertThrows(
                IllegalArgumentException.class,
                () -> new RedisNodeHealthRegistry(
                        redisTemplate,
                        jsonMapper,
                        0
                )
        );

        // A negative TTL is also invalid.
        assertThrows(
                IllegalArgumentException.class,
                () -> new RedisNodeHealthRegistry(
                        redisTemplate,
                        jsonMapper,
                        -1000
                )
        );
    }

    @Test
    void saveShouldPropagateRedisFailure() {
        stubRedisOperations();

        StorageNodeHealthState state = new StorageNodeHealthState(
                "storage-node-1",
                true,
                Instant.now(),
                "Node is healthy."
        );

        // Simulate Redis being unavailable during the write.
        doThrow(
                new DataAccessResourceFailureException(
                        "Redis is unavailable"
                )
        ).when(valueOperations).set(
                anyString(),
                anyString(),
                any(Duration.class)
        );

        // The registry currently propagates Redis failures to its caller.
        assertThrows(
                DataAccessResourceFailureException.class,
                () -> registry.save(state)
        );
    }


    @Test
    void findShouldPropagateRedisFailure() {
        stubRedisOperations();

        String key = "storeapp:node-health:storage-node-1";

        // Simulate Redis being unavailable during the read.
        when(valueOperations.get(key)).thenThrow(
                new DataAccessResourceFailureException(
                        "Redis is unavailable"
                )
        );

        // The registry currently propagates Redis read failures.
        assertThrows(
                DataAccessResourceFailureException.class,
                () -> registry.find("storage-node-1")
        );
    }
}