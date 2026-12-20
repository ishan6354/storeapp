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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Service
@RequiredArgsConstructor
public class StorageNodeHealthMonitor {

    private static final Logger log =
            LoggerFactory.getLogger(StorageNodeHealthMonitor.class);

    private final StorageNodeProperties nodeProperties;

    private final StorageNodeClient storageNodeClient;

    // Thread-safe storage because scheduled checks and service calls
    // may access node health information concurrently.
    private final ConcurrentMap<String, StorageNodeHealthState> nodeStates =
            new ConcurrentHashMap<>();

    // Perform an initial health check after the coordinator starts.
    @EventListener(ApplicationReadyEvent.class)
    public void initializeHealthChecks() {

        log.info("Starting initial storage-node health checks.");

        checkAllNodes();
    }

    // Periodically check every configured storage node.
    @Scheduled(
            fixedDelayString = "${storeapp.node-monitor.interval-ms:10000}"
    )
    public void monitorNodes() {

        checkAllNodes();
    }

    private void checkAllNodes() {

        // Check each configured node independently.
        for (StorageNodeProperties.Node node : nodeProperties.nodes()) {

            checkNode(node);
        }
    }

    private void checkNode(StorageNodeProperties.Node node) {

        Instant checkedAt = Instant.now();

        try {

            // Ask the storage node whether its application is operational.
            StorageNodeHealthResponse response =
                    storageNodeClient.checkHealth(node);

            // Validate the response rather than trusting any HTTP 200 response.
            boolean healthy = response != null
                    && node.id().equals(response.nodeId())
                    && "UP".equalsIgnoreCase(response.status());

            if (!healthy) {

                // Preserve the diagnostic information returned by the node.
                String detail = response == null
                        ? "Storage node returned an empty health response."
                        : response.detail();

                nodeStates.put(
                        node.id(),
                        new StorageNodeHealthState(
                                node.id(),
                                false,
                                checkedAt,
                                detail
                        )
                );

                log.warn(
                        "Storage node {} is not ready: {}",
                        node.id(),
                        detail
                );

                return;
            }

            // Record the successful health check.
            nodeStates.put(
                    node.id(),
                    new StorageNodeHealthState(
                            node.id(),
                            true,
                            checkedAt,
                            "Storage node is operational."
                    )
            );

            log.debug(
                    "Storage node {} is healthy.",
                    node.id()
            );

        } catch (RuntimeException exception) {

            // A network error, timeout or HTTP failure means
            // the node cannot currently be confirmed as healthy.
            nodeStates.put(
                    node.id(),
                    new StorageNodeHealthState(
                            node.id(),
                            false,
                            checkedAt,
                            exception.getMessage()
                    )
            );

            log.warn(
                    "Health check failed for storage node {}: {}",
                    node.id(),
                    exception.getMessage()
            );
        }
    }

    // Return only nodes whose latest health check succeeded.
    public List<StorageNodeProperties.Node> getAvailableNodes() {

        return nodeProperties.nodes()
                .stream()
                .filter(node -> {

                    StorageNodeHealthState state =
                            nodeStates.get(node.id());

                    return state != null && state.available();
                })
                .toList();
    }

    // Retrieve the latest health state of one node.
    public StorageNodeHealthState getNodeState(String nodeId) {

        return nodeStates.get(nodeId);
    }

    // Retrieve the latest states of all configured nodes.
    public List<StorageNodeHealthState> getAllNodeStates() {

        return nodeProperties.nodes()
                .stream()
                .map(node -> {

                    StorageNodeHealthState state =
                            nodeStates.get(node.id());

                    // A node without a successful initial check is UNKNOWN.
                    if (state == null) {
                        return new StorageNodeHealthState(
                                node.id(),
                                false,
                                null,
                                "Health check has not completed yet."
                        );
                    }

                    return state;
                })
                .toList();
    }
}