package com.stranger.application.service;

// DTO returned by a storage node's detailed health endpoint.
import com.stranger.application.api.dto.response.StorageNodeHealthResponse;

// Contains the configured addresses and IDs of storage nodes.
import com.stranger.application.config.StorageNodeProperties;

// Represents the health information stored in Redis.
import com.stranger.application.service.records.StorageNodeHealthState;

// Handles HTTP communication with storage nodes.
import com.stranger.application.storage.StorageNodeClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;


/**
 * Monitors the availability of all configured storage nodes.
 *
 * WHY THIS CLASS EXISTS
 *
 * StoreApp distributes object chunks across multiple storage nodes.
 *
 * Before assigning new storage operations to a node, the coordinator
 * needs to know whether that node is currently operational.
 *
 * This service periodically checks every configured storage node
 * and publishes its latest health information to Redis.
 *
 *
 * HEALTH-CHECK STRATEGY
 *
 * A node must pass TWO independent checks:
 *
 * 1. Detailed health check:
 *    - The reported node ID must match its configured ID.
 *    - The application status must be UP.
 *    - Its storage filesystem must be writable.
 *    - It must have sufficient storage space.
 *
 * 2. Readiness check:
 *    - Spring Boot must report that the node is ready
 *      to accept requests.
 *
 * Both checks must succeed for the node to be considered available.
 *
 *
 * WHEN CHECKS RUN
 *
 * - Once when the coordinator finishes starting.
 * - Periodically while the coordinator is running.
 *
 * The default scheduled interval is 10 seconds.
 *
 *
 * REDIS INTEGRATION
 *
 * The resulting StorageNodeHealthState is saved through
 * RedisNodeHealthRegistry.
 *
 * Other application services can query this information instead
 * of independently sending health requests to every storage node.
 *
 *
 * FAILURE HANDLING
 *
 * If a storage-node request fails, the node is marked unavailable.
 *
 * If Redis cannot store the resulting health information,
 * the failure is logged.
 *
 * If Redis cannot provide health information to getAvailableNodes(),
 * this service returns an empty list rather than assuming nodes
 * are healthy.
 */
@Service
public class StorageNodeHealthMonitor {

    private static final Logger log =
            LoggerFactory.getLogger(StorageNodeHealthMonitor.class);


    /*
     * Provides the configured storage-node IDs and addresses.
     *
     * The monitor uses this configuration to determine which nodes
     * need to be checked.
     */
    private final StorageNodeProperties nodeProperties;


    /*
     * Sends health and readiness requests to individual storage nodes.
     *
     * The client handles the HTTP communication.
     */
    private final StorageNodeClient storageNodeClient;


    /*
     * Stores and retrieves node-health information in Redis.
     *
     * Redis acts as the shared health registry for other services.
     */
    private final RedisNodeHealthRegistry healthRegistry;

    /*
     * Dedicated bounded executor for independent node checks.
     */
    private final ThreadPoolTaskExecutor healthCheckExecutor;

    /*
     * Prevents startup and scheduled checks from overlapping.
     */
    private final AtomicBoolean healthCheckCycleInProgress =
            new AtomicBoolean(false);

    public StorageNodeHealthMonitor(
            StorageNodeProperties nodeProperties,
            StorageNodeClient storageNodeClient,
            RedisNodeHealthRegistry healthRegistry,
            @Qualifier("storageNodeHealthExecutor")
            ThreadPoolTaskExecutor healthCheckExecutor
    ) {

        this.nodeProperties = nodeProperties;
        this.storageNodeClient = storageNodeClient;
        this.healthRegistry = healthRegistry;
        this.healthCheckExecutor = healthCheckExecutor;
    }


    // ============================================================
    // INITIAL HEALTH CHECK
    // ============================================================

    /**
     * Performs an initial health check after the coordinator starts.
     *
     * ApplicationReadyEvent is published by Spring Boot when
     * the application has finished starting.
     *
     * Running an initial check ensures that StoreApp does not have
     * to wait for the first scheduled execution before learning
     * which storage nodes are available.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void initializeHealthChecks() {

        log.info("Starting initial storage-node health checks.");

        checkAllNodes();
    }


    // ============================================================
    // PERIODIC HEALTH MONITORING
    // ============================================================

    /**
     * Periodically checks every configured storage node.
     *
     * The default interval is 10,000 milliseconds (10 seconds).
     *
     * fixedDelay means Spring waits for the previous execution
     * to finish before starting the next execution after the
     * configured delay.
     */
    @Scheduled(
            fixedDelayString = "${storeapp.node-monitor.interval-ms:10000}"
    )
    public void monitorNodes() {

        checkAllNodes();
    }


    // ============================================================
    // CHECK ALL CONFIGURED NODES
    // ============================================================

    /**
     * Iterates through the configured storage nodes and checks each one.
     *
     * This method is shared by the initial health check and
     * the periodic monitoring task.
     *
     * Keeping iteration in one method avoids duplicating the
     * same node-checking logic in both entry points.
     */
    /**
     * Checks all configured storage nodes concurrently.
     *
     * Each node is submitted independently to the dedicated
     * bounded health-check executor.
     *
     * A slow node therefore cannot delay the health checks
     * or Redis updates of other nodes.
     *
     * The current monitoring cycle waits for submitted checks
     * to finish before releasing the overlap guard.
     */
    private void checkAllNodes() {

        if (!healthCheckCycleInProgress.compareAndSet(false, true)) {

            log.debug(
                    "Skipping storage-node health checks because "
                            + "the previous monitoring cycle is still running."
            );

            return;
        }

        List<CompletableFuture<Void>> checks = new ArrayList<>();

        try {

            List<StorageNodeProperties.Node> nodes =
                    nodeProperties.nodes();

            if (nodes.isEmpty()) {
                return;
            }

            /*
             * Submit every node independently.
             *
             * The executor runs up to three checks concurrently.
             */
            for (StorageNodeProperties.Node node : nodes) {

                checks.add(
                        CompletableFuture.runAsync(
                                () -> checkNode(node),
                                healthCheckExecutor
                        )
                );
            }

            awaitHealthChecks(checks);

        } catch (RejectedExecutionException exception) {

            /*
             * This normally occurs only during executor shutdown.
             *
             * Wait for checks already submitted before allowing
             * another monitoring cycle to begin.
             */
            log.error(
                    "Storage-node health executor rejected a check.",
                    exception
            );

            awaitHealthChecks(checks);

        } finally {

            healthCheckCycleInProgress.set(false);
        }
    }


    /**
     * Waits until all submitted node checks have completed.
     *
     * One unexpected task failure must not prevent the other
     * already-submitted node checks from finishing.
     */
    private void awaitHealthChecks(
            List<CompletableFuture<Void>> checks
    ) {

        if (checks.isEmpty()) {
            return;
        }

        CompletableFuture<Void> allChecks =
                CompletableFuture.allOf(
                        checks.toArray(new CompletableFuture<?>[0])
                );

        try {

            allChecks.join();

        } catch (CompletionException exception) {

            log.error(
                    "An unexpected error occurred during storage-node monitoring.",
                    exception.getCause() == null
                            ? exception
                            : exception.getCause()
            );
        }
    }

    // ============================================================
    // CHECK ONE STORAGE NODE
    // ============================================================

    /**
     * Checks the health of one storage node and stores its result.
     *
     * HEALTH CHECK PROCESS
     *
     * 1. Record when the check started.
     * 2. Request detailed health information.
     * 3. Independently request Spring readiness information.
     * 4. Validate the node identity and reported health.
     * 5. Determine whether the node is available.
     * 6. Create a StorageNodeHealthState.
     * 7. Store that state in Redis.
     *
     * If either HTTP request fails, the node is marked unavailable.
     *
     * Redis storage is handled separately so that a Redis failure
     * does not get confused with a storage-node health failure.
     *
     * @param node configured storage node being checked
     */
    private void checkNode(StorageNodeProperties.Node node) {

        /*
         * Capture the time before performing network requests.
         *
         * This records when the health check began.
         */
        Instant checkedAt = Instant.now();


        /*
         * The result of this method will contain the final health state.
         *
         * It is created after the health checks finish, whether
         * they succeed or fail.
         */
        StorageNodeHealthState state;


        // ========================================================
        // PART 1: CHECK STORAGE-NODE HEALTH
        // ========================================================

        try {

            /*
             * Request detailed health information from the node.
             *
             * This response includes:
             *
             * - Node identity.
             * - Application status.
             * - Whether storage is writable.
             * - Whether sufficient storage space remains.
             * - Additional diagnostic information.
             */
            StorageNodeHealthResponse response =
                    storageNodeClient.checkHealth(node);


            /*
             * Perform a separate readiness check.
             *
             * The detailed health endpoint and readiness endpoint
             * answer different questions.
             *
             * A node may report healthy storage but still not be
             * ready to accept application requests.
             */
            boolean ready = storageNodeClient.checkReadiness(node);


            /*
             * Validate that the response belongs to the configured node.
             *
             * This prevents accidentally trusting a response from
             * an unexpected storage-node identity.
             */
            boolean validResponse = response != null
                    && node.id().equals(response.nodeId());


            /*
             * Evaluate the information returned by the detailed
             * health endpoint.
             *
             * All conditions must be satisfied:
             *
             * 1. The response must be valid.
             * 2. Application status must be UP.
             * 3. Storage must be writable.
             * 4. Sufficient storage space must be available.
             */
            boolean reportedHealthy = validResponse
                    && "UP".equalsIgnoreCase(response.status())
                    && response.storageWritable()
                    && response.sufficientSpace();


            /*
             * Final availability decision.
             *
             * Both detailed health and readiness must succeed.
             */
            boolean healthy = ready && reportedHealthy;


            // ====================================================
            // DETERMINE THE REASON FOR THE HEALTH RESULT
            // ====================================================

            /*
             * This message explains why the node was considered
             * healthy or unavailable.
             */
            String detail;


            // No response was received from the detailed health endpoint.
            if (response == null) {

                detail = "Empty health response.";

            }


            // The response came from an unexpected node identity.
            else if (!node.id().equals(response.nodeId())) {

                detail = "Storage node ID does not match configured node ID.";

            }


            // The storage filesystem cannot accept writes.
            else if (!response.storageWritable()) {

                detail = "Storage filesystem is not writable.";

            }


            // The storage node does not have sufficient free space.
            else if (!response.sufficientSpace()) {

                detail = "Insufficient storage space.";

            }


            // The storage application reports a status other than UP.
            else if (!"UP".equalsIgnoreCase(response.status())) {

                detail = response.detail();

            }


            // Detailed health passed, but readiness did not.
            else if (!ready) {

                detail = "Storage node readiness probe is DOWN.";

            }


            // All health and readiness checks succeeded.
            else {

                detail = "Storage node is operational.";
            }


            /*
             * Build the final health-state record.
             *
             * This record will be stored in Redis so that other
             * application components can retrieve it.
             */
            state = new StorageNodeHealthState(
                    node.id(),
                    healthy,
                    checkedAt,
                    detail
            );


        } catch (RuntimeException exception) {

            /*
             * A failed HTTP request or another runtime failure
             * means the node's health cannot currently be confirmed.
             *
             * Fail closed: mark the node unavailable.
             */
            state = new StorageNodeHealthState(
                    node.id(),
                    false,
                    checkedAt,
                    exception.getMessage()
            );
        }


        // ========================================================
        // PART 2: SAVE THE RESULT IN REDIS
        // ========================================================

        try {

            /*
             * Publish the latest health state to Redis.
             *
             * The registry applies the configured TTL so that
             * old health information eventually expires.
             */
            healthRegistry.save(state);


            /*
             * Unavailable nodes deserve a warning because they
             * may affect upload, download and replication operations.
             */
            if (!state.available()) {

                log.warn(
                        "Storage node {} is unavailable: {}",
                        node.id(),
                        state.detail()
                );
            }

        } catch (RuntimeException exception) {

            /*
             * The health result was calculated, but Redis could not
             * store it.
             *
             * Log the problem separately from the actual node health
             * check. Redis availability is a different concern.
             */
            log.error(
                    "Unable to update Redis health state for node {}.",
                    node.id(),
                    exception
            );
        }
    }


    // ============================================================
    // RETRIEVE AVAILABLE NODES
    // ============================================================

    /**
     * Returns configured nodes whose latest Redis health state
     * marks them as available.
     *
     * IMPORTANT:
     *
     * This method does not perform fresh HTTP health checks.
     *
     * It reads the most recently stored health information from Redis.
     *
     * The Redis TTL ensures that sufficiently old health information
     * expires instead of being trusted indefinitely.
     *
     * If Redis is unavailable or its health information cannot
     * be retrieved, this method returns an empty list.
     *
     * This is a fail-closed decision:
     *
     * StoreApp must not assume a node is healthy when its health
     * cannot be verified.
     *
     * @return configured storage nodes currently marked available
     */
    public List<StorageNodeProperties.Node> getAvailableNodes() {

        try {

            /*
             * Start with every configured storage node.
             *
             * Keep only nodes whose Redis entry exists and
             * explicitly reports available = true.
             */
            return nodeProperties.nodes()
                    .stream()
                    .filter(node ->

                            healthRegistry.find(node.id())
                                    .map(StorageNodeHealthState::available)
                                    .orElse(false)

                    )
                    .toList();


        } catch (RuntimeException exception) {

            /*
             * A Redis failure means we cannot reliably determine
             * which nodes are healthy.
             *
             * Returning an empty list prevents downstream services
             * from sending operations to unverified nodes.
             */
            log.error(
                    "Unable to retrieve storage-node health information from Redis. "
                            + "No storage nodes will be considered available.",
                    exception
            );


            return List.of();
        }
    }
}