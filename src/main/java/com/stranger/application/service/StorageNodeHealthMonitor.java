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

            // Ask the storage node for its latest readiness information.
            StorageNodeHealthResponse response =
                    storageNodeClient.checkHealth(node);

            boolean healthy = response != null
                    && node.id().equals(response.nodeId())
                    && "UP".equalsIgnoreCase(response.status());

            String detail = response == null
                    ? "Empty health response."
                    : response.detail();

            state = new StorageNodeHealthState(
                    node.id(),
                    healthy,
                    checkedAt,
                    healthy ? "Storage node is operational." : detail
            );

        } catch (RuntimeException exception) {

            // An unsuccessful health request means the node
            // cannot currently be confirmed as healthy.
            state = new StorageNodeHealthState(
                    node.id(),
                    false,
                    checkedAt,
                    exception.getMessage()
            );
        }

        // Store the latest health state in Redis.
        // If Redis is unavailable, don't silently treat this
        // node as healthy in the shared registry.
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
    public List<StorageNodeProperties.Node> getAvailableNodes() {

        return nodeProperties.nodes()
                .stream()
                .filter(node ->
                        healthRegistry.find(node.id())
                                .map(StorageNodeHealthState::available)
                                .orElse(false)
                )
                .toList();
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