package com.stranger.application.service;

import com.stranger.application.api.dto.response.StorageNodeHealthResponse;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.service.records.StorageNodeHealthState;
import com.stranger.application.storage.StorageNodeClient;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class StorageNodeHealthMonitor {

    private static final Logger log =
            LoggerFactory.getLogger(StorageNodeHealthMonitor.class);

    private final StorageNodeProperties nodeProperties;
    private final StorageNodeClient storageNodeClient;

    // Redis is now our shared node-health registry.
    private final RedisNodeHealthRegistry healthRegistry;

    // Check all configured storage nodes when the coordinator starts.
    @EventListener(ApplicationReadyEvent.class)
    public void initializeHealthChecks() {

        log.info("Starting initial storage-node health checks.");

        checkAllNodes();
    }

    // Periodically refresh node-health information in Redis.
    @Scheduled(
            fixedDelayString = "${storeapp.node-monitor.interval-ms:10000}"
    )
    public void monitorNodes() {

        checkAllNodes();
    }

    private void checkAllNodes() {

        for (StorageNodeProperties.Node node : nodeProperties.nodes()) {

            checkNode(node);
        }
    }

    private void checkNode(StorageNodeProperties.Node node) {

        Instant checkedAt = Instant.now();

        StorageNodeHealthState state;

        try {

            // Obtain detailed health information from the storage node.
            StorageNodeHealthResponse response =
                    storageNodeClient.checkHealth(node);

            // Independently verify that Spring Boot considers the node ready.
            boolean ready = storageNodeClient.checkReadiness(node);

            // Validate the identity and reported health of the node.
            boolean validResponse = response != null
                    && node.id().equals(response.nodeId());

            boolean reportedHealthy = validResponse
                    && "UP".equalsIgnoreCase(response.status())
                    && response.storageWritable()
                    && response.sufficientSpace();

            // A node is available only when both health checks succeed.
            boolean healthy = ready && reportedHealthy;

            // Determine why the node is unavailable.
            String detail;

            if (response == null) {

                detail = "Empty health response.";

            } else if (!node.id().equals(response.nodeId())) {

                detail = "Storage node ID does not match configured node ID.";

            } else if (!response.storageWritable()) {

                detail = "Storage filesystem is not writable.";

            } else if (!response.sufficientSpace()) {

                detail = "Insufficient storage space.";

            } else if (!"UP".equalsIgnoreCase(response.status())) {

                detail = response.detail();

            } else if (!ready) {

                detail = "Storage node readiness probe is DOWN.";

            } else {

                detail = "Storage node is operational.";
            }

            state = new StorageNodeHealthState(
                    node.id(),
                    healthy,
                    checkedAt,
                    detail
            );

        } catch (RuntimeException exception) {

            // A connection failure or unsuccessful health request
            // means the node cannot currently be confirmed as healthy.
            state = new StorageNodeHealthState(
                    node.id(),
                    false,
                    checkedAt,
                    exception.getMessage()
            );
        }

        // Store the latest health state in Redis.
        try {

            healthRegistry.save(state);

            if (!state.available()) {

                log.warn(
                        "Storage node {} is unavailable: {}",
                        node.id(),
                        state.detail()
                );
            }

        } catch (RuntimeException exception) {

            log.error(
                    "Unable to update Redis health state for node {}.",
                    node.id(),
                    exception
            );
        }
    }

    // Return only nodes that have a recent healthy status in Redis.
    // Return only nodes that have a recent healthy status in Redis.
    public List<StorageNodeProperties.Node> getAvailableNodes() {

        try {

            // Retrieve only nodes whose latest recorded health state is available.
            return nodeProperties.nodes()
                    .stream()
                    .filter(node ->
                            healthRegistry.find(node.id())
                                    .map(StorageNodeHealthState::available)
                                    .orElse(false)
                    )
                    .toList();

        } catch (RuntimeException exception) {

            // If Redis is unavailable or contains invalid health data,
            // fail closed instead of assuming storage nodes are healthy.
            log.error(
                    "Unable to retrieve storage-node health information from Redis. "
                            + "No storage nodes will be considered available.",
                    exception
            );

            return List.of();
        }
    }

    public StorageNodeHealthState getNodeState(String nodeId) {

        return healthRegistry.find(nodeId).orElse(null);
    }

    public List<StorageNodeHealthState> getAllNodeStates() {

        return nodeProperties.nodes()
                .stream()
                .map(node ->
                        healthRegistry.find(node.id())
                                .orElse(
                                        new StorageNodeHealthState(
                                                node.id(),
                                                false,
                                                null,
                                                "Health status is unknown or expired."
                                        )
                                )
                )
                .toList();
    }
}