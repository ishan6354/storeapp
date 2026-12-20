package com.stranger.application.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import com.stranger.application.service.records.StorageNodeHealthState;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Optional;

@Service
public class RedisNodeHealthRegistry {

    private static final String KEY_PREFIX = "storix:node-health:";

    private final StringRedisTemplate redisTemplate;
    private final JsonMapper jsonMapper;
    private final Duration healthTtl;


    public RedisNodeHealthRegistry(
            StringRedisTemplate redisTemplate,
            JsonMapper jsonMapper,
            @Value("${storeapp.node-monitor.health-ttl-ms:30000}")
            long healthTtlMillis
    ) {
        this.redisTemplate = redisTemplate;
        this.jsonMapper = jsonMapper;

        if (healthTtlMillis <= 0) {
            throw new IllegalArgumentException(
                    "Node health TTL must be positive."
            );
        }

        this.healthTtl = Duration.ofMillis(healthTtlMillis);
    }

    public void save(StorageNodeHealthState state) {

        try {
            String json = jsonMapper.writeValueAsString(state);

            redisTemplate.opsForValue().set(
                    getKey(state.nodeId()),
                    json,
                    healthTtl
            );

        } catch (JacksonException exception) {
            throw new IllegalStateException(
                    "Unable to serialize storage-node health information.",
                    exception
            );
        }
    }

    public Optional<StorageNodeHealthState> find(String nodeId) {

        // Retrieve the node's latest health information.
        String json = redisTemplate.opsForValue().get(
                getKey(nodeId)
        );

        // No Redis entry means its health is currently unknown.
        if (json == null) {
            return Optional.empty();
        }

        try {
            StorageNodeHealthState state = jsonMapper.readValue(
                    json,
                    StorageNodeHealthState.class
            );

            return Optional.of(state);

        } catch (JacksonException exception) {
            throw new IllegalStateException(
                    "Unable to deserialize storage-node health information.",
                    exception
            );
        }
    }

    private String getKey(String nodeId) {

        return KEY_PREFIX + nodeId;
    }
}