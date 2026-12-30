package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.client.RagClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class QdrantCleanupWorkerTest {

    private QdrantCleanupStateService stateService;
    private RagClient ragClient;

    private QdrantCleanupWorker worker;

    private static final Duration LEASE_DURATION =
            Duration.ofSeconds(120);

    private final QdrantCleanupTask task =
            new QdrantCleanupTask(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "document",
                    UUID.randomUUID(),
                    1
            );

    @BeforeEach
    void setUp() {

        stateService = mock(QdrantCleanupStateService.class);
        ragClient = mock(RagClient.class);

        when(ragClient.isConfigured()).thenReturn(true);

        worker = new QdrantCleanupWorker(
                stateService,
                ragClient,
                5,
                120,
                10,
                3600
        );
    }

    @Test
    void shouldCompleteSuccessfullyDeletedVersion() {

        when(stateService.claimAvailable(1, LEASE_DURATION))
                .thenReturn(List.of(task), List.of());

        when(ragClient.deleteIndexVersion(
                task.ownerId(),
                task.objectId(),
                task.indexVersionId(),
                task.sourceType()
        )).thenReturn(3);

        when(stateService.markCompleted(task)).thenReturn(true);

        worker.processAvailableTasks();

        verify(ragClient).deleteIndexVersion(
                task.ownerId(),
                task.objectId(),
                task.indexVersionId(),
                task.sourceType()
        );

        verify(stateService).markCompleted(task);

        verify(stateService, never()).scheduleRetry(
                any(),
                any(),
                any()
        );
    }

    @Test
    void shouldScheduleRetryWhenPythonDeletionFails() {

        when(stateService.claimAvailable(1, LEASE_DURATION))
                .thenReturn(List.of(task), List.of());

        when(ragClient.deleteIndexVersion(
                any(),
                any(),
                any(),
                any()
        )).thenThrow(
                new IllegalStateException("Python service unavailable")
        );

        worker.processAvailableTasks();

        verify(stateService).scheduleRetry(
                eq(task),
                eq(Duration.ofSeconds(10)),
                eq("Python service unavailable")
        );

        verify(stateService, never()).markCompleted(task);
    }

    @Test
    void shouldUseExponentialBackoffForLaterAttempts() {

        QdrantCleanupTask laterAttempt =
                new QdrantCleanupTask(
                        task.indexVersionId(),
                        task.ownerId(),
                        task.objectId(),
                        task.sourceType(),
                        task.leaseToken(),
                        3
                );

        when(stateService.claimAvailable(1, LEASE_DURATION))
                .thenReturn(List.of(laterAttempt), List.of());

        when(ragClient.deleteIndexVersion(
                any(),
                any(),
                any(),
                any()
        )).thenThrow(
                new IllegalStateException("Temporary failure")
        );

        worker.processAvailableTasks();

        // Attempt 3: 10 * 2^(3-1) = 40 seconds.
        verify(stateService).scheduleRetry(
                eq(laterAttempt),
                eq(Duration.ofSeconds(40)),
                eq("Temporary failure")
        );
    }

    @Test
    void shouldNotRetryWhenCleanupLeaseHasBeenLost() {

        when(stateService.claimAvailable(1, LEASE_DURATION))
                .thenReturn(List.of(task), List.of());

        when(ragClient.deleteIndexVersion(
                any(),
                any(),
                any(),
                any()
        )).thenReturn(2);

        when(stateService.markCompleted(task)).thenReturn(false);

        worker.processAvailableTasks();

        verify(stateService).markCompleted(task);

        verify(stateService, never()).scheduleRetry(
                any(),
                any(),
                any()
        );
    }

    @Test
    void shouldStopWhenNoCleanupTasksAreAvailable() {

        when(stateService.claimAvailable(1, LEASE_DURATION))
                .thenReturn(List.of());

        worker.processAvailableTasks();

        verify(ragClient, never()).deleteIndexVersion(
                any(),
                any(),
                any(),
                any()
        );

        verify(stateService, never()).markCompleted(any());
    }

    @Test
    void shouldNotProcessTasksWhenClaimingFails() {

        when(stateService.claimAvailable(1, LEASE_DURATION))
                .thenThrow(
                        new IllegalStateException("Database unavailable")
                );

        worker.processAvailableTasks();

        verify(ragClient, never()).deleteIndexVersion(
                any(),
                any(),
                any(),
                any()
        );
    }
    @Test
    void shouldRemainIdleWhenSharedTokenIsMissing() {

        when(ragClient.isConfigured()).thenReturn(false);

        // Construction must succeed even without the shared token.
        worker = new QdrantCleanupWorker(
                stateService,
                ragClient,
                5,
                120,
                10,
                3600
        );

        worker.processAvailableTasks();

        // No database claims should happen.
        verify(stateService, never())
                .claimAvailable(1, LEASE_DURATION);

        // No Python API calls should happen.
        verify(ragClient, never()).deleteIndexVersion(
                any(),
                any(),
                any(),
                any()
        );
    }
    @Test
    void shouldRejectInvalidWorkerConfiguration() {

        assertThrows(
                IllegalArgumentException.class,
                () -> new QdrantCleanupWorker(
                        stateService,
                        ragClient,
                        0,
                        120,
                        10,
                        3600
                )
        );
    }

    @Test
    void shouldPreventOverflowInRetryDelayCalculation() {

        QdrantCleanupTask laterAttempt =
                new QdrantCleanupTask(
                        task.indexVersionId(),
                        task.ownerId(),
                        task.objectId(),
                        task.sourceType(),
                        task.leaseToken(),
                        3
                );

        worker = new QdrantCleanupWorker(
                stateService,
                ragClient,
                5,
                120,
                Long.MAX_VALUE / 2 + 1,
                Long.MAX_VALUE
        );

        when(stateService.claimAvailable(1, LEASE_DURATION))
                .thenReturn(List.of(laterAttempt), List.of());

        when(ragClient.deleteIndexVersion(
                any(),
                any(),
                any(),
                any()
        )).thenThrow(
                new IllegalStateException("Temporary failure")
        );

        worker.processAvailableTasks();

        verify(stateService).scheduleRetry(
                eq(laterAttempt),
                eq(Duration.ofSeconds(Long.MAX_VALUE)),
                eq("Temporary failure")
        );
    }
}