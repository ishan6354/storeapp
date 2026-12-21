package com.stranger.application.service;

// Exception type used for Jackson serialization/deserialization failures.
import tools.jackson.core.JacksonException;

// Jackson mapper used to convert Java objects into JSON and back.
import tools.jackson.databind.json.JsonMapper;

import com.stranger.application.service.records.StorageNodeHealthState;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;


/**
 * Stores and retrieves storage-node health information using Redis.
 *
 * WHY THIS CLASS EXISTS
 *
 * The coordinator periodically checks whether its configured
 * storage nodes are operational.
 *
 * Each health check produces a StorageNodeHealthState containing:
 *
 * - The storage-node ID.
 * - Whether the node is available.
 * - When the health check occurred.
 * - A description of the node's current condition.
 *
 * This class stores that information in Redis so that other
 * application services can retrieve the latest known health state.
 *
 *
 * HOW THE DATA IS STORED
 *
 * Each storage node has its own Redis key.
 *
 * Example:
 *
 * storeapp:node-health:storage-node-1
 *
 * The value is a JSON representation of StorageNodeHealthState.
 *
 *
 * WHY USE A TTL?
 *
 * TTL means Time To Live.
 *
 * It specifies how long a Redis entry should exist before
 * Redis automatically expires it.
 *
 * The default health TTL is 30 seconds.
 *
 * The health monitor normally refreshes entries every 10 seconds.
 *
 * If the coordinator stops updating a node's health information,
 * Redis eventually removes the stale entry.
 *
 * A missing entry is treated as unknown health, not healthy.
 *
 *
 * RESPONSIBILITY BOUNDARY
 *
 * This class only handles Redis storage and JSON conversion.
 *
 * It does not:
 *
 * - Contact storage nodes.
 * - Decide whether a node is healthy.
 * - Schedule health checks.
 *
 * Those responsibilities belong to StorageNodeHealthMonitor.
 */
@Service
public class RedisNodeHealthRegistry {

    /*
     * Common prefix for all storage-node health entries.
     *
     * The actual Redis key also contains the individual node ID.
     *
     * Example:
     * storeapp:node-health:storage-node-1
     */
    private static final String KEY_PREFIX = "storeapp:node-health:";


    /*
     * Spring's Redis template for reading and writing String values.
     *
     * We store JSON as a String, so StringRedisTemplate is suitable here.
     */
    private final StringRedisTemplate redisTemplate;


    /*
     * Converts StorageNodeHealthState objects into JSON
     * and converts retrieved JSON back into Java objects.
     */
    private final JsonMapper jsonMapper;


    /*
     * How long a node's health information should remain in Redis.
     *
     * Redis automatically expires entries after this duration
     * unless they are refreshed.
     */
    private final Duration healthTtl;


    /**
     * Creates the Redis health registry.
     *
     * The constructor receives its dependencies from Spring.
     *
     * It also validates the configured TTL because a zero or
     * negative expiration duration would make health information
     * expire immediately or behave incorrectly.
     *
     * @param redisTemplate Spring Redis client
     * @param jsonMapper Jackson JSON mapper
     * @param healthTtlMillis health-entry lifetime in milliseconds
     */
    public RedisNodeHealthRegistry(
            StringRedisTemplate redisTemplate,
            JsonMapper jsonMapper,
            @Value("${storeapp.node-monitor.health-ttl-ms:30000}")
            long healthTtlMillis
    ) {

        this.redisTemplate = redisTemplate;
        this.jsonMapper = jsonMapper;


        /*
         * A health entry must have a positive lifetime.
         *
         * Reject invalid configuration during application startup
         * rather than allowing the registry to operate incorrectly.
         */
        if (healthTtlMillis <= 0) {

            throw new IllegalArgumentException(
                    "Node health TTL must be positive."
            );
        }


        /*
         * Convert the configured millisecond value into a Duration.
         *
         * Duration makes time-related operations easier to understand
         * than repeatedly passing raw numbers.
         */
        this.healthTtl = Duration.ofMillis(healthTtlMillis);
    }


    // ============================================================
    // SAVE NODE HEALTH
    // ============================================================

    /**
     * Stores the latest health information for a storage node.
     *
     * PROCESS
     *
     * 1. Convert the Java health-state object into JSON.
     * 2. Generate the Redis key using the node ID.
     * 3. Store the JSON value with the configured TTL.
     *
     * Saving another health state for the same node replaces
     * its previous value and refreshes its expiration time.
     *
     * @param state latest health information for a storage node
     *
     * @throws IllegalStateException if JSON serialization fails
     */
    public void save(StorageNodeHealthState state) {

        try {

            /*
             * Convert the Java record into JSON.
             *
             * For example, StorageNodeHealthState becomes a JSON
             * string containing its node ID, availability,
             * last-check time and diagnostic detail.
             */
            String json = jsonMapper.writeValueAsString(state);


            /*
             * Save the JSON in Redis.
             *
             * opsForValue() provides Redis operations for simple
             * key-value entries.
             *
             * The third argument sets the expiration duration.
             */
            redisTemplate.opsForValue().set(
                    getKey(state.nodeId()),
                    json,
                    healthTtl
            );

        } catch (JacksonException exception) {

            /*
             * Convert the Jackson exception into an application-level
             * IllegalStateException.
             *
             * The original exception is retained as the cause
             * so that the serialization problem can be investigated.
             */
            throw new IllegalStateException(
                    "Unable to serialize storage-node health information.",
                    exception
            );
        }
    }


    // ============================================================
    // FIND NODE HEALTH
    // ============================================================

    /**
     * Retrieves the latest known health information for a node.
     *
     * PROCESS
     *
     * 1. Generate the Redis key for the requested node.
     * 2. Retrieve its JSON value.
     * 3. Return Optional.empty() if the key does not exist.
     * 4. Convert the JSON back into StorageNodeHealthState.
     *
     * A missing key can mean:
     *
     * - The node has not been checked yet.
     * - Its health entry expired.
     * - Its health information was removed.
     *
     * A missing entry must not be interpreted as a healthy node.
     *
     * @param nodeId ID of the storage node
     *
     * @return Optional containing the health state if available
     *
     * @throws IllegalStateException if JSON deserialization fails
     */
    public Optional<StorageNodeHealthState> find(String nodeId) {

        /*
         * Retrieve the node's latest JSON health information.
         */
        String json = redisTemplate.opsForValue().get(
                getKey(nodeId)
        );


        /*
         * A null result means Redis has no entry for this node.
         *
         * This can happen when its health information has expired.
         *
         * Optional.empty() explicitly represents the absence of a value.
         */
        if (json == null) {

            return Optional.empty();
        }


        try {

            /*
             * Convert the retrieved JSON string into the Java record.
             *
             * This allows the rest of the application to work with
             * StorageNodeHealthState instead of manually reading JSON.
             */
            StorageNodeHealthState state = jsonMapper.readValue(
                    json,
                    StorageNodeHealthState.class
            );


            // Return the successfully reconstructed health state.
            return Optional.of(state);

        } catch (JacksonException exception) {

            /*
             * The Redis entry exists, but its JSON could not be read.
             *
             * This indicates invalid or incompatible stored data.
             *
             * Report the problem instead of silently treating the
             * corrupted entry as a healthy node.
             */
            throw new IllegalStateException(
                    "Unable to deserialize storage-node health information.",
                    exception
            );
        }
    }


    // ============================================================
    // REDIS KEY GENERATION
    // ============================================================

    /**
     * Generates the Redis key for a particular storage node.
     *
     * Example:
     *
     * Input:
     * storage-node-1
     *
     * Output:
     * storeapp:node-health:storage-node-1
     *
     * Keeping key generation in one method prevents save() and find()
     * from constructing different keys for the same node.
     *
     * @param nodeId storage-node identifier
     * @return corresponding Redis key
     */
    private String getKey(String nodeId) {

        return KEY_PREFIX + nodeId;
    }
}