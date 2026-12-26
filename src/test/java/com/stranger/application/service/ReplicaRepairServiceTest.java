package com.stranger.application.service;

import com.stranger.application.api.dto.response.StoredChunkResponse;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.exception.ObjectUnavailableException;
import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.UnderReplicatedChunkProjection;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;

import java.io.IOException;
import java.io.OutputStream;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.security.MessageDigest;

import java.time.Duration;
import java.time.Instant;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReplicaRepairServiceTest {

    private static final UUID OBJECT_ID = UUID.fromString(
            "8e3e1ab6-efac-46c4-8423-37f2376ad43b"
    );

    private static final int CHUNK_NUMBER = 1;

    private static final UUID LEASE_TOKEN = UUID.randomUUID();

    private static final int REPLICATION_FACTOR = 2;

    // Original data that should be copied during replica repair.
    private static final byte[] CHUNK_DATA =
            "StoreApp replica repair test data"
                    .getBytes(StandardCharsets.UTF_8);

    // Expected SHA-256 checksum of the original chunk.
    private static final String EXPECTED_CHECKSUM =
            calculateChecksum(CHUNK_DATA);

    // Three configured storage nodes.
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
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private StorageNodeClient storageNodeClient;

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    @Mock
    private ChunkPlacementService placementService;

    @Mock
    private DistributedChunkMetadataService metadataService;

    @Mock
    private StoreAppMetrics storeAppMetrics;

    @Mock
    private UnderReplicatedChunkProjection chunkProjection;

    private StorageNodeProperties nodeProperties;

    private RepairLeaseHeartbeatService heartbeatService;

    private ReplicaRepairService repairService;

    @BeforeEach
    void setUp() {

        // Configure the three-node StoreApp cluster.
        nodeProperties = new StorageNodeProperties(
                List.of(NODE_1, NODE_2, NODE_3),
                REPLICATION_FACTOR
        );

        // Create a real heartbeat service.
        // Its renewal interval is longer than the duration of these tests.
        heartbeatService = new RepairLeaseHeartbeatService(
                metadataService,
                30,
                29 * 60
        );

        // Construct the actual repair service with mocked dependencies.
        repairService = new ReplicaRepairService(
                replicaRepository,
                storageNodeClient,
                healthMonitor,
                placementService,
                metadataService,
                nodeProperties,
                heartbeatService,
                storeAppMetrics
        );

        // Configure the repair lease duration.
        ReflectionTestUtils.setField(
                repairService,
                "repairLeaseMinutes",
                30L
        );

        // Configure only the projection values used by every test.
        when(chunkProjection.getObjectId())
                .thenReturn(OBJECT_ID);

        when(chunkProjection.getChunkNumber())
                .thenReturn(CHUNK_NUMBER);
    }

    @AfterEach
    void shutDownHeartbeatService() {

        // Stop the heartbeat scheduler after every test.
        heartbeatService.shutdown();
    }

    // =========================================================
    // TEST 1: Successful replica repair.
    // =========================================================

    @Test
    void repairChunk_shouldRestoreMissingReplicaSuccessfully()
            throws Exception {

        // Arrange: configure healthy sources, destination and lease.
        givenRepairSetup();

        // Make the source return the original chunk contents.
        givenValidSourceData();

        // Capture the temporary file used during repair.
        AtomicReference<Path> temporaryFile = new AtomicReference<>();

        // Configure the destination to confirm successful storage.
        when(storageNodeClient.storeChunk(
                eq(NODE_3),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        )).thenAnswer(invocation -> {

            // Get the temporary resource sent to the destination.
            Resource resource = invocation.getArgument(3);

            // Remember its path for the cleanup assertion.
            Path path = resource.getFile().toPath();

            temporaryFile.set(path);

            // Verify that the actual copied bytes are correct.
            assertArrayEquals(
                    CHUNK_DATA,
                    Files.readAllBytes(path)
            );

            return new StoredChunkResponse(
                    CHUNK_DATA.length,
                    EXPECTED_CHECKSUM
            );
        });

        // Act: execute the actual repair operation.
        boolean repaired = repairService.repairChunk(chunkProjection);

        // Assert: the repair succeeded.
        assertTrue(repaired);

        // Verify that the original source was read.
        verify(storageNodeClient).copyChunkTo(
                eq(NODE_1),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // Verify that the destination received the repaired chunk.
        verify(storageNodeClient).storeChunk(
                eq(NODE_3),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        );

        // Verify that the new replica was marked AVAILABLE.
        verify(metadataService).markRepairReplicaAvailable(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );

        // Verify that a repair lease was acquired.
        verify(metadataService).claimReplicaRepair(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_3.id()),
                anySet(),
                eq(REPLICATION_FACTOR),
                any(Instant.class)
        );

        // Verify that temporary repair data was deleted.
        assertNotNull(temporaryFile.get());

        assertFalse(
                Files.exists(temporaryFile.get().getParent()),
                "Temporary repair directory should be deleted."
        );

        // Verify successful repair metrics.
        verify(storeAppMetrics).recordReplicaRepairAttempt();

        verify(storeAppMetrics).recordReplicaRepairSuccess();

        verify(storeAppMetrics, never())
                .recordReplicaRepairFailure();
    }

    // =========================================================
    // TEST 2: No healthy source replica exists.
    // =========================================================

    @Test
    void repairChunk_shouldRejectWhenNoHealthySourceExists() {

        // Arrange: an AVAILABLE replica exists in metadata,
        // but none of its storage nodes are healthy.
        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(
                availableReplica(NODE_1.id())
        ));

        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of());

        // Act and assert: repair cannot proceed without a healthy source.
        assertThrows(
                ObjectUnavailableException.class,
                () -> repairService.repairChunk(chunkProjection)
        );

        // No target selection or lease acquisition should occur.
        verifyNoInteractions(placementService);
        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
    }

    // =========================================================
    // TEST 3: No healthy destination exists.
    // =========================================================

    @Test
    void repairChunk_shouldReturnFalseWhenNoRepairTargetExists()
            throws Exception {

        // Arrange: source replica is healthy.
        givenHealthySource();

        // No eligible destination is available.
        when(placementService.selectRepairTarget(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                anySet()
        )).thenReturn(Optional.empty());

        // Act: attempt repair.
        boolean repaired = repairService.repairChunk(chunkProjection);

        // Assert: repair is deferred until another worker pass.
        assertFalse(repaired);

        // A repair lease must not be acquired.
        verify(metadataService, never())
                .claimReplicaRepair(
                        any(),
                        anyInt(),
                        any(),
                        anySet(),
                        anyInt(),
                        any()
                );

        // No physical storage operation should occur.
        verifyNoInteractions(storageNodeClient);
    }

    // =========================================================
    // TEST 4: Another coordinator owns the repair lease.
    // =========================================================

    @Test
    void repairChunk_shouldStopWhenRepairLeaseCannotBeClaimed()
            throws Exception {

        // Arrange: source and destination nodes are available.
        givenHealthySource();

        when(placementService.selectRepairTarget(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                anySet()
        )).thenReturn(Optional.of(NODE_3));

        // Simulate another coordinator already owning the repair.
        when(metadataService.claimReplicaRepair(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_3.id()),
                anySet(),
                eq(REPLICATION_FACTOR),
                any(Instant.class)
        )).thenReturn(Optional.empty());

        // Act: attempt repair.
        boolean repaired = repairService.repairChunk(chunkProjection);

        // Assert: this coordinator must not perform physical I/O.
        assertFalse(repaired);

        verifyNoInteractions(storageNodeClient);

        // Metrics only begin after successful lease acquisition.
        verify(storeAppMetrics, never())
                .recordReplicaRepairAttempt();
    }

    // =========================================================
    // TEST 5: Source data fails integrity verification.
    // =========================================================

    @Test
    void repairChunk_shouldRejectCorruptedSourceData()
            throws Exception {

        // Arrange: configure source, destination and repair lease.
        givenRepairSetup();

        // Supply incorrect source contents.
        byte[] corruptedData =
                "incorrect chunk contents"
                        .getBytes(StandardCharsets.UTF_8);

        doAnswer(invocation -> {

            // Write corrupted bytes into the temporary destination.
            OutputStream output = invocation.getArgument(3);

            output.write(corruptedData);

            return null;

        }).when(storageNodeClient).copyChunkTo(
                eq(NODE_1),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // Act and assert: source checksum verification must fail.
        assertThrows(
                ObjectIntegrityException.class,
                () -> repairService.repairChunk(chunkProjection)
        );

        // The corrupted source must never reach the destination.
        verify(storageNodeClient, never())
                .storeChunk(
                        any(),
                        any(),
                        anyInt(),
                        any(Resource.class)
                );

        // The repair attempt must be marked FAILED.
        verify(metadataService).markRepairReplicaFailed(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );

        // The destination must never be marked AVAILABLE.
        verify(metadataService, never())
                .markRepairReplicaAvailable(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );
    }

    // =========================================================
    // TEST 6: Destination returns an incorrect checksum.
    // =========================================================

    @Test
    void repairChunk_shouldRejectIncorrectDestinationChecksum()
            throws Exception {

        // Arrange: configure valid source data and acquire a lease.
        givenRepairSetup();

        // The source itself contains correct data.
        givenValidSourceData();

        // Destination claims to have stored different data.
        when(storageNodeClient.storeChunk(
                eq(NODE_3),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        )).thenReturn(
                new StoredChunkResponse(
                        CHUNK_DATA.length,
                        "0000000000000000000000000000000000000000000000000000000000000000"
                )
        );

        // Act and assert: destination verification must fail.
        assertThrows(
                ObjectIntegrityException.class,
                () -> repairService.repairChunk(chunkProjection)
        );

        // The destination replica should be marked FAILED.
        verify(metadataService).markRepairReplicaFailed(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );

        // Metadata must not declare the destination AVAILABLE.
        verify(metadataService, never())
                .markRepairReplicaAvailable(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );
    }

    // =========================================================
    // TEST 7: Destination returns HTTP 409 Conflict.
    // =========================================================

    @Test
    void repairChunk_shouldMarkConflictingDestinationAsCorrupt()
            throws Exception {

        // Arrange: configure valid source data and acquire a lease.
        givenRepairSetup();

        // The source returns the correct contents.
        givenValidSourceData();

        // Simulate HTTP 409 from the destination storage node.
        HttpClientErrorException.Conflict conflict =
                (HttpClientErrorException.Conflict)
                        HttpClientErrorException.create(
                                HttpStatus.CONFLICT,
                                "Conflict",
                                HttpHeaders.EMPTY,
                                new byte[0],
                                StandardCharsets.UTF_8
                        );

        when(storageNodeClient.storeChunk(
                eq(NODE_3),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        )).thenThrow(conflict);

        // Simulate successful transition to CORRUPT.
        when(metadataService.markRepairReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        )).thenReturn(true);

        // Act and assert: the original conflict is propagated.
        HttpClientErrorException.Conflict thrown =
                assertThrows(
                        HttpClientErrorException.Conflict.class,
                        () -> repairService.repairChunk(chunkProjection)
                );

        assertSame(conflict, thrown);

        // The conflicting destination must be marked CORRUPT.
        verify(metadataService).markRepairReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );

        // A conflict is counted as a repair failure.
        verify(storeAppMetrics).recordReplicaRepairFailure();

        // The destination must not be marked AVAILABLE.
        verify(metadataService, never())
                .markRepairReplicaAvailable(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );
    }

    // =========================================================
    // TEST 8: First source fails, second source succeeds.
    // =========================================================

    @Test
    void repairChunk_shouldTryAnotherSourceWhenFirstSourceFails()
            throws Exception {

        // Arrange: two healthy source replicas exist.
        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(
                availableReplica(NODE_1.id()),
                availableReplica(NODE_2.id())
        ));

        // All three nodes are healthy.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1, NODE_2, NODE_3));

        // Select Node 3 as the destination.
        when(placementService.selectRepairTarget(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                anySet()
        )).thenReturn(Optional.of(NODE_3));

        // Acquire the repair lease.
        givenRepairLease();

        // Supply the expected chunk size and checksum.
        // These are required for source integrity verification.
        when(chunkProjection.getSizeBytes())
                .thenReturn((long) CHUNK_DATA.length);

        when(chunkProjection.getChecksumSha256())
                .thenReturn(EXPECTED_CHECKSUM);

        // The first source fails with an I/O error.
        doAnswer(invocation -> {
            throw new IOException(
                    "First source is temporarily unavailable."
            );
        }).when(storageNodeClient).copyChunkTo(
                eq(NODE_1),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // The second source returns the correct bytes.
        doAnswer(invocation -> {

            OutputStream output = invocation.getArgument(3);

            output.write(CHUNK_DATA);

            return null;

        }).when(storageNodeClient).copyChunkTo(
                eq(NODE_2),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // The destination confirms successful storage.
        when(storageNodeClient.storeChunk(
                eq(NODE_3),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        )).thenReturn(
                new StoredChunkResponse(
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                )
        );

        // Act: execute repair.
        boolean repaired = repairService.repairChunk(chunkProjection);

        // Assert: the second source successfully restored the replica.
        assertTrue(repaired);

        // Verify that the first source was attempted.
        verify(storageNodeClient).copyChunkTo(
                eq(NODE_1),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // Verify that the second source was attempted.
        verify(storageNodeClient).copyChunkTo(
                eq(NODE_2),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // Verify that the repaired replica was marked AVAILABLE.
        verify(metadataService).markRepairReplicaAvailable(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );

        // Verify successful repair metrics.
        verify(storeAppMetrics).recordReplicaRepairSuccess();
    }

    // =========================================================
    // TEST HELPER METHODS.
    // =========================================================

    private void givenHealthySource() {

        // Return one existing AVAILABLE source replica.
        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(
                availableReplica(NODE_1.id())
        ));

        // Make all configured nodes healthy.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1, NODE_2, NODE_3));
    }

    private void givenRepairSetup() {

        // Configure the source replica and healthy nodes.
        givenHealthySource();

        // Provide the expected metadata required for integrity checking.
        when(chunkProjection.getSizeBytes())
                .thenReturn((long) CHUNK_DATA.length);

        when(chunkProjection.getChecksumSha256())
                .thenReturn(EXPECTED_CHECKSUM);

        // Select Node 3 as the repair destination.
        when(placementService.selectRepairTarget(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                anySet()
        )).thenReturn(Optional.of(NODE_3));

        // Simulate successful repair lease acquisition.
        givenRepairLease();
    }

    private void givenValidSourceData() throws Exception {

        // Configure the source to return the original chunk bytes.
        doAnswer(invocation -> {

            OutputStream output = invocation.getArgument(3);

            output.write(CHUNK_DATA);

            return null;

        }).when(storageNodeClient).copyChunkTo(
                eq(NODE_1),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );
    }

    private void givenRepairLease() {

        // Give the current coordinator ownership of the repair.
        when(metadataService.claimReplicaRepair(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_3.id()),
                anySet(),
                eq(REPLICATION_FACTOR),
                any(Instant.class)
        )).thenReturn(Optional.of(LEASE_TOKEN));
    }

    private ObjectChunkReplica availableReplica(String nodeId) {

        // Create a replica with its actual composite identity.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                nodeId
        );

        // Mark the existing physical copy as AVAILABLE.
        replica.markAvailable();

        return replica;
    }

    private static String calculateChecksum(byte[] data) {

        // Calculate the SHA-256 checksum of the expected test data.
        try {

            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                    digest.digest(data)
            );

        } catch (Exception exception) {

            throw new IllegalStateException(
                    "Unable to calculate test checksum.",
                    exception
            );
        }
    }
}