package com.stranger.application.worker;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkAvailabilityStatus;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.UnderReplicatedChunkProjection;
import com.stranger.application.service.ChunkAvailabilityService;
import com.stranger.application.service.DistributedChunkMetadataService;
import com.stranger.application.service.ReplicaRepairService;
import com.stranger.application.service.StorageNodeHealthMonitor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReplicaRepairWorkerTest {

    private static final UUID OBJECT_ID = UUID.fromString(
            "8e3e1ab6-efac-46c4-8423-37f2376ad43b"
    );

    private static final int REPLICATION_FACTOR = 2;

    private static final int BATCH_SIZE = 50;

    private static final StorageNodeProperties.Node NODE_1 =
            new StorageNodeProperties.Node(
                    "storage-node-1",
                    "http://localhost:8081"
            );

    private static final StorageNodeProperties.Node NODE_2 =
            new StorageNodeProperties.Node(
                    "storage-node-2",
                    "http://localhost:8082"
            );

    private static final StorageNodeProperties.Node NODE_3 =
            new StorageNodeProperties.Node(
                    "storage-node-3",
                    "http://localhost:8083"
            );

    @Mock
    private ObjectChunkRepository chunkRepository;

    @Mock
    private ReplicaRepairService repairService;

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    @Mock
    private DistributedChunkMetadataService metadataService;

    @Mock
    private ChunkAvailabilityService availabilityService;

    private StorageNodeProperties nodeProperties;

    private ReplicaRepairWorker repairWorker;

    @BeforeEach
    void setUp() {

        // Configure the three-node StoreApp cluster.
        nodeProperties = new StorageNodeProperties(
                List.of(NODE_1, NODE_2, NODE_3),
                REPLICATION_FACTOR
        );

        // Construct the actual worker using mocked dependencies.
        repairWorker = new ReplicaRepairWorker(
                chunkRepository,
                repairService,
                healthMonitor,
                nodeProperties,
                metadataService,
                availabilityService
        );

        // Configure the batch size normally injected by Spring.
        ReflectionTestUtils.setField(
                repairWorker,
                "batchSize",
                BATCH_SIZE
        );
    }

    // =========================================================
    // TEST 1: Recover expired claims before checking new repairs.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldRecoverExpiredClaimsFirst() {

        // Arrange: only one storage node is healthy.
        // The replication factor requires two nodes.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1));

        // Act: execute the repair worker.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: expired repair claims are recovered first.
        InOrder order = inOrder(metadataService, healthMonitor);

        order.verify(metadataService)
                .recoverExpiredRepairClaims(BATCH_SIZE);

        order.verify(healthMonitor)
                .getAvailableNodes();

        // Insufficient healthy nodes means the repository query is skipped.
        verifyNoInteractions(chunkRepository);
        verifyNoInteractions(availabilityService);
        verifyNoInteractions(repairService);
    }

    // =========================================================
    // TEST 2: No under-replicated chunks exist.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldDoNothingWhenNoCandidatesExist() {

        // Arrange: all three nodes are healthy.
        givenHealthyCluster();

        // The database returns an empty candidate list.
        when(chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                REPLICATION_FACTOR,
                BATCH_SIZE,
                List.of(NODE_1.id(), NODE_2.id(), NODE_3.id())
        )).thenReturn(List.of());

        // Act.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: no availability assessment or repair is necessary.
        verifyNoInteractions(availabilityService);
        verifyNoInteractions(repairService);

        // No chunk was selected, so no repair-check timestamp is needed.
        verify(chunkRepository, never())
                .markRepairChecked(any(UUID.class), anyInt());
    }

    // =========================================================
    // TEST 3: Chunk has already become healthy.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldSkipAlreadyHealthyChunk()
            throws IOException {

        // Arrange: create one under-replicated candidate.
        givenHealthyClusterWithCandidate();

        UnderReplicatedChunkProjection chunk = createChunk(1);

        // Another process has already restored the replication factor.
        givenAssessment(
                chunk,
                ChunkAvailabilityStatus.HEALTHY
        );

        when(chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                eq(REPLICATION_FACTOR),
                eq(BATCH_SIZE),
                anyList()
        )).thenReturn(List.of(chunk));

        // Act.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: an already healthy chunk must not be repaired again.
        verify(repairService, never()).repairChunk(any());

        // Its examination must still be recorded.
        verify(chunkRepository).markRepairChecked(OBJECT_ID, 1);
    }

    // =========================================================
    // TEST 4: Chunk has confirmed data loss.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldSkipConfirmedDataLoss()
            throws IOException {

        // Arrange.
        givenHealthyClusterWithCandidate();

        UnderReplicatedChunkProjection chunk = createChunk(1);

        // Every recorded replica has been confirmed unusable.
        givenAssessment(
                chunk,
                ChunkAvailabilityStatus.CONFIRMED_LOSS
        );

        when(chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                eq(REPLICATION_FACTOR),
                eq(BATCH_SIZE),
                anyList()
        )).thenReturn(List.of(chunk));

        // Act.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: the worker must not attempt reconstruction
        // when no usable source replica exists.
        verify(repairService, never()).repairChunk(any());

        // Confirm that the skipped chunk was examined.
        verify(chunkRepository).markRepairChecked(OBJECT_ID, 1);
    }

    // =========================================================
    // TEST 5: All available replicas are temporarily unreachable.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldSkipTemporarilyUnavailableChunk()
            throws IOException {

        // Arrange.
        givenHealthyClusterWithCandidate();

        UnderReplicatedChunkProjection chunk = createChunk(1);

        givenAssessment(
                chunk,
                ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE
        );

        when(chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                eq(REPLICATION_FACTOR),
                eq(BATCH_SIZE),
                anyList()
        )).thenReturn(List.of(chunk));

        // Act.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: do not begin a repair without a reachable source.
        verify(repairService, never()).repairChunk(any());

        // Temporarily unavailable chunks must also move through
        // the repair scheduling queue.
        verify(chunkRepository).markRepairChecked(OBJECT_ID, 1);
    }

    // =========================================================
    // TEST 6: No verified source copy is currently available.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldSkipWhenNoVerifiedCopyExists()
            throws IOException {

        // Arrange.
        givenHealthyClusterWithCandidate();

        UnderReplicatedChunkProjection chunk = createChunk(1);

        givenAssessment(
                chunk,
                ChunkAvailabilityStatus.NO_VERIFIED_COPY
        );

        when(chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                eq(REPLICATION_FACTOR),
                eq(BATCH_SIZE),
                anyList()
        )).thenReturn(List.of(chunk));

        // Act.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: the worker waits rather than repairing from
        // an unverified source.
        verify(repairService, never()).repairChunk(any());

        verify(chunkRepository).markRepairChecked(OBJECT_ID, 1);
    }

    // =========================================================
    // TEST 7: A degraded chunk should be repaired.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldRepairDegradedChunk()
            throws IOException {

        // Arrange.
        givenHealthyClusterWithCandidate();

        UnderReplicatedChunkProjection chunk = createChunk(1);

        // One usable replica exists, but the required RF is two.
        givenAssessment(
                chunk,
                ChunkAvailabilityStatus.DEGRADED
        );

        when(chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                eq(REPLICATION_FACTOR),
                eq(BATCH_SIZE),
                anyList()
        )).thenReturn(List.of(chunk));

        when(repairService.repairChunk(chunk))
                .thenReturn(true);

        // Act.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: the repair service must be invoked.
        verify(repairService).repairChunk(chunk);

        verify(chunkRepository).markRepairChecked(OBJECT_ID, 1);
    }

    // =========================================================
    // TEST 8: One failed repair must not stop other chunks.
    // =========================================================

    @Test
    void repairUnderReplicatedChunks_shouldContinueAfterIndividualFailure()
            throws IOException {

        // Arrange: create two under-replicated chunks.
        givenHealthyCluster();

        // Both candidates need their repair-check timestamps recorded.
        givenRepairCheckSucceeds();

        UnderReplicatedChunkProjection chunk1 = createChunk(1);
        UnderReplicatedChunkProjection chunk2 = createChunk(2);

        when(chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                eq(REPLICATION_FACTOR),
                eq(BATCH_SIZE),
                anyList()
        )).thenReturn(List.of(chunk1, chunk2));

        // Both chunks are degraded and need repair.
        givenAssessment(
                chunk1,
                ChunkAvailabilityStatus.DEGRADED
        );

        givenAssessment(
                chunk2,
                ChunkAvailabilityStatus.DEGRADED
        );

        // The first repair fails with an I/O error.
        doThrow(new IOException("Temporary storage-node failure"))
                .when(repairService)
                .repairChunk(chunk1);

        // The second repair succeeds.
        when(repairService.repairChunk(chunk2))
                .thenReturn(true);

        // Act.
        repairWorker.repairUnderReplicatedChunks();

        // Assert: failure of the first chunk must not prevent
        // the second chunk from being processed.
        verify(repairService).repairChunk(chunk1);

        verify(repairService).repairChunk(chunk2);

        // Both chunks must have their examination timestamps updated.
        verify(chunkRepository).markRepairChecked(OBJECT_ID, 1);
        verify(chunkRepository).markRepairChecked(OBJECT_ID, 2);
    }

    // =========================================================
    // HELPER METHODS
    // =========================================================

    /**
     * Configure all three storage nodes as healthy.
     */
    private void givenHealthyCluster() {

        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1, NODE_2, NODE_3));
    }

    /**
     * Configure a healthy cluster containing repair candidates.
     *
     * The repair-check update must return one row so that the
     * worker continues processing the candidate.
     */
    private void givenHealthyClusterWithCandidate() {

        givenHealthyCluster();

        givenRepairCheckSucceeds();
    }

    /**
     * Configure the repository to confirm that the logical chunk
     * exists when its repair-check timestamp is updated.
     *
     * This applies to every object and chunk number in the test.
     */
    private void givenRepairCheckSucceeds() {

        when(chunkRepository.markRepairChecked(
                any(UUID.class),
                anyInt()
        )).thenReturn(1);
    }

    /**
     * Create a mock database projection for a logical chunk.
     */
    private UnderReplicatedChunkProjection createChunk(int chunkNumber) {

        UnderReplicatedChunkProjection chunk =
                mock(UnderReplicatedChunkProjection.class);

        when(chunk.getObjectId())
                .thenReturn(OBJECT_ID);

        when(chunk.getChunkNumber())
                .thenReturn(chunkNumber);

        return chunk;
    }

    /**
     * Configure the availability assessment for a chunk.
     */
    private void givenAssessment(
            UnderReplicatedChunkProjection chunk,
            ChunkAvailabilityStatus status
    ) {

        int chunkNumber = chunk.getChunkNumber();

        when(availabilityService.assess(
                OBJECT_ID,
                chunkNumber
        )).thenReturn(status);
    }
}