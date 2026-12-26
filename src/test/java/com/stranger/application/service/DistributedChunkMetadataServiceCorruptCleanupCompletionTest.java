package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.context.ApplicationEventPublisher;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DistributedChunkMetadataServiceCorruptCleanupCompletionTest {

    private static final UUID OBJECT_ID = UUID.randomUUID();

    private static final int CHUNK_NUMBER = 1;

    private static final String NODE_ID = "storage-node-3";

    private static final UUID LEASE_TOKEN = UUID.randomUUID();

    @Mock
    private ObjectChunkRepository chunkRepository;

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private ApplicationEventPublisher applicationEventPublisher;

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private StoredObject storedObject;

    @Mock
    private ObjectChunk logicalChunk;

    private DistributedChunkMetadataService metadataService;

    @BeforeEach
    void setUp() {

        // Configure the same storage-node topology used by StoreApp.
        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(
                                new StorageNodeProperties.Node(
                                        "storage-node-1",
                                        "http://localhost:8081"
                                ),
                                new StorageNodeProperties.Node(
                                        "storage-node-2",
                                        "http://localhost:8082"
                                ),
                                new StorageNodeProperties.Node(
                                        NODE_ID,
                                        "http://localhost:8083"
                                )
                        ),
                        2
                );

        // Construct the actual metadata service.
        metadataService = new DistributedChunkMetadataService(
                chunkRepository,
                replicaRepository,
                applicationEventPublisher,
                nodeProperties,
                objectRepository,
                org.mockito.Mockito.mock(
                        com.stranger.application.repository.UploadSessionRepository.class
                )
        );
    }

    // =========================================================
    // SUCCESSFUL FINALIZATION
    // =========================================================

    @Test
    void markCorruptReplicaCleaned_shouldMarkReplicaMissing() {

        // Arrange: create a CORRUPT replica with an active cleanup lease.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        givenParent(ObjectStatus.ACTIVE);
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: finalize the physical cleanup.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert: finalization succeeds.
        assertTrue(result);

        // The replica must now be MISSING.
        assertEquals(
                ChunkReplicaStatus.MISSING,
                replica.getStatus()
        );

        // Successful cleanup must clear the cleanup lease.
        assertNull(replica.getCleanupLeaseToken());
        assertNull(replica.getCleanupLeaseUntil());

        // Persist the state transition.
        verify(replicaRepository).saveAndFlush(replica);
    }

    @Test
    void markCorruptReplicaCleaned_shouldAllowDeletingParentWithExpiredDeletionLease() {

        // Arrange: the parent is DELETING, but its deletion lease expired.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        givenParent(ObjectStatus.DELETING);

// Simulate successfully acquiring the parent-object lock.
// The active deletion lease should stop finalization before chunk locking.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        when(storedObject.getDeletionLeaseToken())
                .thenReturn(UUID.randomUUID());

        when(storedObject.getDeletionLeaseUntil())
                .thenReturn(Instant.now().minusSeconds(60));

        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: expired deletion ownership must not block recovery.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert: cleanup can be finalized.
        assertTrue(result);

        assertEquals(
                ChunkReplicaStatus.MISSING,
                replica.getStatus()
        );

        verify(replicaRepository).saveAndFlush(replica);
    }

    // =========================================================
    // DELETION COORDINATION
    // =========================================================

    @Test
    void markCorruptReplicaCleaned_shouldRejectActiveDeletionLease() {

        // Arrange: another coordinator currently owns deletion.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        givenParent(ObjectStatus.DELETING);

        // Simulate successfully acquiring the parent-object lock.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        when(storedObject.getDeletionLeaseToken())
                .thenReturn(UUID.randomUUID());

        when(storedObject.getDeletionLeaseUntil())
                .thenReturn(futureLease());

        // Act: finalization must be rejected before locking the chunk.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert: the cleanup was not finalized.
        assertFalse(result);

        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                replica.getStatus()
        );

        // The chunk lock must never be requested.
        verify(chunkRepository, never())
                .findForRepair(OBJECT_ID, CHUNK_NUMBER);

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markCorruptReplicaCleaned_shouldRejectUnsupportedParentState() {

        // Arrange: a failed object cannot undergo replica finalization.
        givenParent(ObjectStatus.FAILED);

// Simulate successfully acquiring the parent-object lock.
// FAILED is rejected before the chunk repository is accessed.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        // Act.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert.
        assertFalse(result);

        verify(chunkRepository, never())
                .findForRepair(OBJECT_ID, CHUNK_NUMBER);

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // CLEANUP LEASE OWNERSHIP
    // =========================================================

    @Test
    void markCorruptReplicaCleaned_shouldRejectWrongLeaseToken() {

        // Arrange: another coordinator owns the cleanup lease.
        UUID anotherToken = UUID.randomUUID();

        ObjectChunkReplica replica = corruptReplicaWithLease(
                anotherToken,
                futureLease()
        );

        givenParent(ObjectStatus.ACTIVE);
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: attempt finalization using the wrong token.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert: ownership verification fails.
        assertFalse(result);

        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                replica.getStatus()
        );

        assertEquals(
                anotherToken,
                replica.getCleanupLeaseToken()
        );

        assertNotNull(replica.getCleanupLeaseUntil());

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markCorruptReplicaCleaned_shouldRejectExpiredCleanupLease() {

        // Arrange: the cleanup lease has expired.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                Instant.now().minusSeconds(60)
        );

        givenParent(ObjectStatus.ACTIVE);
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert: an expired cleanup lease cannot finalize the operation.
        assertFalse(result);

        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                replica.getStatus()
        );

        // The lease must remain untouched.
        assertEquals(
                LEASE_TOKEN,
                replica.getCleanupLeaseToken()
        );

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markCorruptReplicaCleaned_shouldRejectNullLeaseToken() {

        // Arrange.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        givenParent(ObjectStatus.ACTIVE);
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: a null token cannot prove ownership.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                null
        );

        // Assert.
        assertFalse(result);

        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                replica.getStatus()
        );

        assertEquals(
                LEASE_TOKEN,
                replica.getCleanupLeaseToken()
        );

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // REPLICA STATE VALIDATION
    // =========================================================

    @Test
    void markCorruptReplicaCleaned_shouldRejectNonCorruptReplica() {

        // Arrange: the replica is AVAILABLE, not CORRUPT.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        );

        replica.markAvailable();

        assertTrue(
                replica.tryClaimCleanup(
                        LEASE_TOKEN,
                        futureLease()
                )
        );

        givenParent(ObjectStatus.ACTIVE);
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert: corrupt cleanup must not finalize an AVAILABLE replica.
        assertFalse(result);

        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                replica.getStatus()
        );

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // MISSING DATABASE RECORDS
    // =========================================================

    @Test
    void markCorruptReplicaCleaned_shouldReturnFalseWhenParentIsMissing() {

        // Arrange: the parent object no longer exists.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.empty());

        // Act.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert.
        assertFalse(result);

        verify(chunkRepository, never())
                .findForRepair(OBJECT_ID, CHUNK_NUMBER);

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markCorruptReplicaCleaned_shouldReturnFalseWhenChunkIsMissing() {

        // Arrange.
        givenParent(ObjectStatus.ACTIVE);

        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        when(chunkRepository.findForRepair(OBJECT_ID, CHUNK_NUMBER))
                .thenReturn(Optional.empty());

        // Act.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert.
        assertFalse(result);

        verify(replicaRepository, never())
                .findForRepairUpdate(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID
                );

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markCorruptReplicaCleaned_shouldReturnFalseWhenReplicaIsMissing() {

        // Arrange.
        givenParent(ObjectStatus.ACTIVE);

        givenParentAndChunkLocks();

        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.empty());

        // Act.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert.
        assertFalse(result);

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // LOCK ORDER
    // =========================================================

    @Test
    void markCorruptReplicaCleaned_shouldAcquireLocksInCorrectOrder() {

        // Arrange.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        givenParent(ObjectStatus.ACTIVE);
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act.
        boolean result = metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert.
        assertTrue(result);

        // Parent → logical chunk → individual replica.
        InOrder lockOrder = inOrder(
                objectRepository,
                chunkRepository,
                replicaRepository
        );

        lockOrder.verify(objectRepository)
                .findForDeletion(OBJECT_ID);

        lockOrder.verify(chunkRepository)
                .findForRepair(OBJECT_ID, CHUNK_NUMBER);

        lockOrder.verify(replicaRepository)
                .findForRepairUpdate(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID
                );
    }

    // =========================================================
    // TEST HELPER METHODS
    // =========================================================

    private ObjectChunkReplica corruptReplicaWithLease(
            UUID token,
            Instant leaseUntil
    ) {

        // Create a replica with the correct composite identity.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        );

        // Move the replica into the CORRUPT state.
        replica.markCorrupt();

        // Assign the cleanup lease.
        assertTrue(
                replica.tryClaimCleanup(token, leaseUntil)
        );

        return replica;
    }

    private void givenParent(ObjectStatus status) {

        // Configure the parent state used by the finalization helper.
        when(storedObject.getStatus())
                .thenReturn(status);
    }

    private void givenParentAndChunkLocks() {

        // Simulate successfully locking the parent object.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        // Simulate successfully locking the logical chunk.
        when(chunkRepository.findForRepair(OBJECT_ID, CHUNK_NUMBER))
                .thenReturn(Optional.of(logicalChunk));
    }

    private void givenLockedReplica(ObjectChunkReplica replica) {

        // Simulate the pessimistic replica lock returning this replica.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.of(replica));
    }

    private Instant futureLease() {

        // Keep the lease valid throughout the test.
        return Instant.now().plus(Duration.ofMinutes(10));
    }
}
