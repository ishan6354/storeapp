package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.CorruptReplicaProjection;
import com.stranger.application.repository.ReplicaVerificationProjection;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CorruptReplicaCleanupServiceTest {

    private static final UUID OBJECT_ID =
            UUID.fromString("8e3e1ab6-efac-46c4-8423-37f2376ad43b");

    private static final int CHUNK_NUMBER = 1;

    private static final String NODE_ID = "storage-node-3";

    private static final String VERIFIED_NODE_ID = "storage-node-1";

    private static final UUID CLEANUP_LEASE_TOKEN = UUID.randomUUID();

    private static final UUID VERIFICATION_LEASE_TOKEN = UUID.randomUUID();

    private static final StorageNodeProperties.Node NODE =
            new StorageNodeProperties.Node(
                    NODE_ID,
                    "http://localhost:8083"
            );

    private static final StorageNodeProperties.Node VERIFIED_NODE =
            new StorageNodeProperties.Node(
                    VERIFIED_NODE_ID,
                    "http://localhost:8081"
            );

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    @Mock
    private StorageNodeClient storageNodeClient;

    @Mock
    private DistributedChunkMetadataService metadataService;

    @Mock
    private ReplicaVerificationService replicaVerificationService;

    @Mock
    private CorruptReplicaProjection replicaProjection;

    @Mock
    private ReplicaVerificationProjection candidateProjection;

    @Mock
    private ReplicaVerificationService.VerifiedReplicaLease verifiedLease;

    private CorruptReplicaCleanupService cleanupService;

    @BeforeEach
    void setUp() {

        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(
                                VERIFIED_NODE,
                                new StorageNodeProperties.Node(
                                        "storage-node-2",
                                        "http://localhost:8082"
                                ),
                                NODE
                        ),
                        2
                );

        cleanupService = new CorruptReplicaCleanupService(
                nodeProperties,
                healthMonitor,
                storageNodeClient,
                metadataService,
                replicaVerificationService
        );

        ReflectionTestUtils.setField(
                cleanupService,
                "cleanupLeaseMinutes",
                10L
        );
    }

    // =========================================================
    // SUCCESSFUL CLEANUP
    // =========================================================

    @Test
    void cleanupCorruptReplica_shouldVerifyAlternateBeforeDeletion()
            throws Exception {

        givenTargetProjection();
        givenHealthyNodes();
        givenCandidate();
        givenSuccessfulVerification();
        givenCleanupLease();

        when(metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                CLEANUP_LEASE_TOKEN
        )).thenReturn(true);

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        assertTrue(cleaned);

        // The alternate must be physically verified before cleanup.
        InOrder order = inOrder(
                replicaVerificationService,
                metadataService,
                storageNodeClient
        );

        order.verify(replicaVerificationService)
                .verifyReplicaForCorruptCleanup(candidateProjection);

        order.verify(metadataService).claimCorruptReplicaCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                eq(VERIFIED_NODE_ID),
                eq(VERIFICATION_LEASE_TOKEN),
                any(Instant.class)
        );

        order.verify(storageNodeClient).deleteChunk(
                NODE,
                OBJECT_ID,
                CHUNK_NUMBER
        );

        order.verify(metadataService).markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                CLEANUP_LEASE_TOKEN
        );

        // Both operation leases must be released.
        verify(metadataService).releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                CLEANUP_LEASE_TOKEN
        );

        verify(verifiedLease).close();
    }

    // =========================================================
    // ALTERNATE COPY SAFETY
    // =========================================================

    @Test
    void cleanupCorruptReplica_shouldPreserveFileWhenNoAlternateExists()
            throws Exception {

        givenTargetProjection();
        givenHealthyNodes();

        when(metadataService.findAvailableReplicasForCorruptCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                anyList()
        )).thenReturn(List.of());

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        assertFalse(cleaned);

        verifyNoInteractions(replicaVerificationService);
        verify(storageNodeClient, never())
                .deleteChunk(any(), any(), anyInt());

        verify(metadataService, never()).claimCorruptReplicaCleanup(
                any(),
                anyInt(),
                any(),
                any(),
                any(),
                any()
        );
    }

    @Test
    void cleanupCorruptReplica_shouldPreserveFileWhenAlternateFailsVerification()
            throws Exception {

        givenTargetProjection();
        givenHealthyNodes();
        givenCandidate();

        // The physical copy does not pass verification.
        when(replicaVerificationService.verifyReplicaForCorruptCleanup(
                candidateProjection
        )).thenReturn(Optional.empty());

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        assertFalse(cleaned);

        verify(storageNodeClient, never())
                .deleteChunk(any(), any(), anyInt());

        verify(metadataService, never()).claimCorruptReplicaCleanup(
                any(),
                anyInt(),
                any(),
                any(),
                any(),
                any()
        );
    }

    @Test
    void cleanupCorruptReplica_shouldTryAnotherCandidateAfterIoFailure()
            throws Exception {

        ReplicaVerificationProjection secondCandidate =
                mock(ReplicaVerificationProjection.class);

        givenTargetProjection();
        givenHealthyNodes();

        when(metadataService.findAvailableReplicasForCorruptCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                anyList()
        )).thenReturn(List.of(candidateProjection, secondCandidate));

        when(replicaVerificationService.verifyReplicaForCorruptCleanup(
                candidateProjection
        )).thenThrow(new IOException("Temporary node failure"));

        when(replicaVerificationService.verifyReplicaForCorruptCleanup(
                secondCandidate
        )).thenReturn(Optional.of(verifiedLease));

        when(verifiedLease.nodeId())
                .thenReturn(VERIFIED_NODE_ID);

        when(verifiedLease.leaseToken())
                .thenReturn(VERIFICATION_LEASE_TOKEN);

        givenCleanupLease();

        when(metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                CLEANUP_LEASE_TOKEN
        )).thenReturn(true);

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        assertTrue(cleaned);

        verify(replicaVerificationService)
                .verifyReplicaForCorruptCleanup(candidateProjection);

        verify(replicaVerificationService)
                .verifyReplicaForCorruptCleanup(secondCandidate);

        verify(storageNodeClient).deleteChunk(
                NODE,
                OBJECT_ID,
                CHUNK_NUMBER
        );

        verify(verifiedLease).close();
    }

    // =========================================================
    // CLEANUP LEASE OWNERSHIP
    // =========================================================

    @Test
    void cleanupCorruptReplica_shouldStopWhenCleanupLeaseCannotBeClaimed()
            throws Exception {

        givenTargetProjection();
        givenHealthyNodes();
        givenCandidate();
        givenSuccessfulVerification();

        when(metadataService.claimCorruptReplicaCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                eq(VERIFIED_NODE_ID),
                eq(VERIFICATION_LEASE_TOKEN),
                any(Instant.class)
        )).thenReturn(Optional.empty());

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        assertFalse(cleaned);

        verify(storageNodeClient, never())
                .deleteChunk(any(), any(), anyInt());

        // The successfully verified alternate must still be released.
        verify(verifiedLease).close();
    }

    // =========================================================
    // PHYSICAL DELETION FAILURE
    // =========================================================

    @Test
    void cleanupCorruptReplica_shouldPreserveMetadataWhenPhysicalDeletionFails()
            throws Exception {

        givenTargetProjection();
        givenHealthyNodes();
        givenCandidate();
        givenSuccessfulVerification();
        givenCleanupLease();

        doThrow(new RestClientException("Storage node deletion failed"))
                .when(storageNodeClient)
                .deleteChunk(NODE, OBJECT_ID, CHUNK_NUMBER);

        assertThrows(
                RestClientException.class,
                () -> cleanupService.cleanupCorruptReplica(
                        replicaProjection
                )
        );

        verify(metadataService, never()).markCorruptReplicaCleaned(
                any(),
                anyInt(),
                any(),
                any()
        );

        verify(metadataService).releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                CLEANUP_LEASE_TOKEN
        );

        verify(verifiedLease).close();
    }

    // =========================================================
    // METADATA TRANSITION FAILURE
    // =========================================================

    @Test
    void cleanupCorruptReplica_shouldReturnFalseWhenMetadataTransitionFails()
            throws Exception {

        givenTargetProjection();
        givenHealthyNodes();
        givenCandidate();
        givenSuccessfulVerification();
        givenCleanupLease();

        when(metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                CLEANUP_LEASE_TOKEN
        )).thenReturn(false);

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        assertFalse(cleaned);

        verify(storageNodeClient).deleteChunk(
                NODE,
                OBJECT_ID,
                CHUNK_NUMBER
        );

        verify(metadataService).releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                CLEANUP_LEASE_TOKEN
        );

        verify(verifiedLease).close();
    }

    // =========================================================
    // STORAGE-NODE VALIDATION
    // =========================================================

    @Test
    void cleanupCorruptReplica_shouldRejectUnhealthyTargetNode()
            throws Exception {

        givenTargetProjection();

        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of());

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        assertFalse(cleaned);

        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
        verifyNoInteractions(replicaVerificationService);
    }

    @Test
    void cleanupCorruptReplica_shouldRejectUnknownStorageNode() {

        when(replicaProjection.getObjectId()).thenReturn(OBJECT_ID);
        when(replicaProjection.getChunkNumber()).thenReturn(CHUNK_NUMBER);
        when(replicaProjection.getNodeId()).thenReturn("unknown-node");

        assertThrows(
                IllegalArgumentException.class,
                () -> cleanupService.cleanupCorruptReplica(
                        replicaProjection
                )
        );

        verifyNoInteractions(healthMonitor);
        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
        verifyNoInteractions(replicaVerificationService);
    }

    @Test
    void cleanupCorruptReplica_shouldRejectNonPositiveLeaseDuration()
            throws Exception {

        givenTargetProjection();
        givenHealthyNodes();

        ReflectionTestUtils.setField(
                cleanupService,
                "cleanupLeaseMinutes",
                0L
        );

        assertThrows(
                IllegalStateException.class,
                () -> cleanupService.cleanupCorruptReplica(
                        replicaProjection
                )
        );

        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
        verifyNoInteractions(replicaVerificationService);
    }

    // =========================================================
    // TEST HELPERS
    // =========================================================

    private void givenTargetProjection() {

        when(replicaProjection.getObjectId())
                .thenReturn(OBJECT_ID);

        when(replicaProjection.getChunkNumber())
                .thenReturn(CHUNK_NUMBER);

        when(replicaProjection.getNodeId())
                .thenReturn(NODE_ID);
    }

    private void givenHealthyNodes() {

        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(VERIFIED_NODE, NODE));
    }

    private void givenCandidate() {

        when(metadataService.findAvailableReplicasForCorruptCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                anyList()
        )).thenReturn(List.of(candidateProjection));
    }

    private void givenSuccessfulVerification() throws IOException {

        when(replicaVerificationService.verifyReplicaForCorruptCleanup(
                candidateProjection
        )).thenReturn(Optional.of(verifiedLease));

        when(verifiedLease.nodeId())
                .thenReturn(VERIFIED_NODE_ID);

        when(verifiedLease.leaseToken())
                .thenReturn(VERIFICATION_LEASE_TOKEN);
    }

    private void givenCleanupLease() {

        when(metadataService.claimCorruptReplicaCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                eq(VERIFIED_NODE_ID),
                eq(VERIFICATION_LEASE_TOKEN),
                any(Instant.class)
        )).thenReturn(Optional.of(CLEANUP_LEASE_TOKEN));
    }
}