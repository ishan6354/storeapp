package com.stranger.application.service;

import com.stranger.application.api.dto.response.StorageNodeHealthResponse;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.service.records.StorageNodeHealthState;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StorageNodeHealthMonitorTest {

    @Mock
    private StorageNodeProperties nodeProperties;

    @Mock
    private StorageNodeClient storageNodeClient;

    @Mock
    private RedisNodeHealthRegistry healthRegistry;

    @Mock
    private StorageNodeProperties.Node nodeOne;

    @Mock
    private StorageNodeProperties.Node nodeTwo;

    private StorageNodeHealthMonitor healthMonitor;

    private ThreadPoolTaskExecutor healthCheckExecutor;

    @BeforeEach
    void setUp() {

        // Create the same bounded executor used by the application.
        healthCheckExecutor = new ThreadPoolTaskExecutor();

        healthCheckExecutor.setCorePoolSize(3);
        healthCheckExecutor.setMaxPoolSize(3);
        healthCheckExecutor.setQueueCapacity(3);

        healthCheckExecutor.initialize();

        healthMonitor = new StorageNodeHealthMonitor(
                nodeProperties,
                storageNodeClient,
                healthRegistry,
                healthCheckExecutor
        );
    }


    @AfterEach
    void tearDown() {

        healthCheckExecutor.shutdown();
    }


    @Test
    void shouldRefreshHealthyNodeWhileAnotherNodeIsUnresponsive() throws Exception {

        CountDownLatch blockedNodeStarted = new CountDownLatch(1);
        CountDownLatch releaseBlockedNode = new CountDownLatch(1);
        CountDownLatch healthyNodeSaved = new CountDownLatch(1);

        when(nodeProperties.nodes())
                .thenReturn(List.of(nodeOne, nodeTwo));

        when(nodeOne.id()).thenReturn("storage-node-1");
        when(nodeTwo.id()).thenReturn("storage-node-2");

        /*
         * Simulate Node 1 becoming unresponsive.
         *
         * Its health request remains blocked until the test
         * explicitly releases it.
         */
        when(storageNodeClient.checkHealth(nodeOne))
                .thenAnswer(invocation -> {

                    blockedNodeStarted.countDown();

                    if (!releaseBlockedNode.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Timed out waiting for blocked-node release."
                        );
                    }

                    return new StorageNodeHealthResponse(
                            "storage-node-1",
                            "UP",
                            Instant.now(),
                            true,
                            true,
                            1024L,
                            "Node is healthy."
                    );
                });

        when(storageNodeClient.checkReadiness(nodeOne))
                .thenReturn(true);

        // Node 2 responds immediately.
        when(storageNodeClient.checkHealth(nodeTwo))
                .thenReturn(new StorageNodeHealthResponse(
                        "storage-node-2",
                        "UP",
                        Instant.now(),
                        true,
                        true,
                        1024L,
                        "Node is healthy."
                ));

        when(storageNodeClient.checkReadiness(nodeTwo))
                .thenReturn(true);

        // Observe when Node 2 successfully updates Redis.
        doAnswer(invocation -> {

            StorageNodeHealthState state = invocation.getArgument(0);

            if ("storage-node-2".equals(state.nodeId())) {
                healthyNodeSaved.countDown();
            }

            return null;

        }).when(healthRegistry).save(any(StorageNodeHealthState.class));

        CompletableFuture<Void> monitoringRun =
                CompletableFuture.runAsync(
                        healthMonitor::monitorNodes
                );

        try {

            assertTrue(
                    blockedNodeStarted.await(2, TimeUnit.SECONDS),
                    "Node 1 health check should have started."
            );

            assertTrue(
                    healthyNodeSaved.await(2, TimeUnit.SECONDS),
                    "Node 2 should update Redis while Node 1 remains blocked."
            );

        } finally {

            // Always release Node 1 so the executor can shut down cleanly.
            releaseBlockedNode.countDown();
        }

        monitoringRun.get(5, TimeUnit.SECONDS);

        // Both node checks must eventually publish their health state.
        verify(healthRegistry).save(argThat(
                state -> "storage-node-1".equals(state.nodeId())
        ));

        verify(healthRegistry).save(argThat(
                state -> "storage-node-2".equals(state.nodeId())
        ));
    }


    @Test
    void getAvailableNodesShouldReturnOnlyHealthyNodes() {

        // Configure two storage nodes.
        when(nodeProperties.nodes())
                .thenReturn(List.of(nodeOne, nodeTwo));

        when(nodeOne.id()).thenReturn("storage-node-1");
        when(nodeTwo.id()).thenReturn("storage-node-2");

        // The first node is healthy.
        when(healthRegistry.find("storage-node-1"))
                .thenReturn(Optional.of(
                        new StorageNodeHealthState(
                                "storage-node-1",
                                true,
                                Instant.now(),
                                "Node is healthy."
                        )
                ));

        // The second node is unavailable.
        when(healthRegistry.find("storage-node-2"))
                .thenReturn(Optional.of(
                        new StorageNodeHealthState(
                                "storage-node-2",
                                false,
                                Instant.now(),
                                "Insufficient storage space."
                        )
                ));

        List<StorageNodeProperties.Node> result =
                healthMonitor.getAvailableNodes();

        // Only the healthy node should be returned.
        assertEquals(List.of(nodeOne), result);
    }


    @Test
    void getAvailableNodesShouldExcludeNodesWithMissingHealthRecords() {

        when(nodeProperties.nodes())
                .thenReturn(List.of(nodeOne));

        when(nodeOne.id()).thenReturn("storage-node-1");

        // Redis has no health record for this node.
        when(healthRegistry.find("storage-node-1"))
                .thenReturn(Optional.empty());

        List<StorageNodeProperties.Node> result =
                healthMonitor.getAvailableNodes();

        // A node with unknown health must not be considered available.
        assertTrue(result.isEmpty());
    }


    @Test
    void getAvailableNodesShouldReturnEmptyWhenRedisFails() {

        when(nodeProperties.nodes())
                .thenReturn(List.of(nodeOne));

        when(nodeOne.id()).thenReturn("storage-node-1");

        // Simulate Redis becoming unavailable during a health lookup.
        when(healthRegistry.find("storage-node-1"))
                .thenThrow(
                        new DataAccessResourceFailureException(
                                "Redis is unavailable"
                        )
                );

        // The monitor must fail closed instead of propagating the exception.
        List<StorageNodeProperties.Node> result =
                assertDoesNotThrow(
                        () -> healthMonitor.getAvailableNodes()
                );

        assertTrue(result.isEmpty());
    }


    @Test
    void getAvailableNodesShouldReturnEmptyWhenNoNodesAreConfigured() {

        when(nodeProperties.nodes()).thenReturn(List.of());

        List<StorageNodeProperties.Node> result =
                healthMonitor.getAvailableNodes();

        assertTrue(result.isEmpty());

        // No Redis lookups should be necessary.
        verifyNoInteractions(healthRegistry);
    }
}