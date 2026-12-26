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
class DistributedChunkMetadataServiceExcessCleanupCompletionTest {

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

    // Mock the parent object returned by the pessimistic-locking query.
    @Mock
    private StoredObject storedObject;

    // Mock the logical chunk returned by the pessimistic-locking query.
    @Mock
    private ObjectChunk logicalChunk;

    private DistributedChunkMetadataService metadataService;

    @BeforeEach
    void setUp() {

        // Configure the same replication factor used by StoreApp.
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
    // EXCESS REPLICA CLEANUP FINALIZATION TESTS
    // =========================================================

    @Test
    void markExcessReplicaCleaned_shouldMarkReplicaMissing() {

        // Arrange: create an AVAILABLE replica with an active cleanup lease.
        ObjectChunkReplica replica = availableReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        // Finalization requires an ACTIVE or DELETING parent object.
        givenActiveParentForFinalization();

        // Simulate successfully locking the parent and logical chunk.
        givenParentAndChunkLocks();

        // Return the replica when its pessimistic lock is requested.
        givenLockedReplica(replica);

        // Act: finalize the physical cleanup.
        metadataService.markExcessReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Assert: the replica is now MISSING.
        assertEquals(
                ChunkReplicaStatus.MISSING,
                replica.getStatus()
        );

        // Its cleanup lease must also be cleared.
        assertNull(replica.getCleanupLeaseToken());
        assertNull(replica.getCleanupLeaseUntil());

        // Persist the metadata transition.
        verify(replicaRepository).saveAndFlush(replica);
    }

    @Test
    void markExcessReplicaCleaned_shouldRejectWrongLeaseToken() {

        // Arrange: another coordinator owns the cleanup lease.
        UUID anotherToken = UUID.randomUUID();

        ObjectChunkReplica replica = availableReplicaWithLease(
                anotherToken,
                futureLease()
        );

        givenActiveParentForFinalization();
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: attempt to finalize cleanup using the wrong token.
        assertThrows(
                IllegalStateException.class,
                () -> metadataService.markExcessReplicaCleaned(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        LEASE_TOKEN
                )
        );

        // The replica must remain AVAILABLE.
        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                replica.getStatus()
        );

        // The original lease must remain untouched.
        assertEquals(
                anotherToken,
                replica.getCleanupLeaseToken()
        );

        assertNotNull(replica.getCleanupLeaseUntil());

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markExcessReplicaCleaned_shouldRejectExpiredLease() {

        // Arrange: create a replica with an expired cleanup lease.
        ObjectChunkReplica replica = availableReplicaWithLease(
                LEASE_TOKEN,
                Instant.now().minusSeconds(60)
        );

        givenActiveParentForFinalization();
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: an expired lease cannot finalize cleanup.
        assertThrows(
                IllegalStateException.class,
                () -> metadataService.markExcessReplicaCleaned(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        LEASE_TOKEN
                )
        );

        // No metadata transition should occur.
        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                replica.getStatus()
        );

        // The expired lease remains unchanged.
        assertEquals(
                LEASE_TOKEN,
                replica.getCleanupLeaseToken()
        );

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markExcessReplicaCleaned_shouldRejectNonAvailableReplica() {

        // Arrange: create a replica that is still PENDING.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        );

        // Assign a cleanup lease to the replica.
        replica.tryClaimCleanup(
                LEASE_TOKEN,
                futureLease()
        );

        givenActiveParentForFinalization();
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: a PENDING replica cannot use excess cleanup finalization.
        assertThrows(
                IllegalStateException.class,
                () -> metadataService.markExcessReplicaCleaned(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        LEASE_TOKEN
                )
        );

        // The replica must remain PENDING.
        assertEquals(
                ChunkReplicaStatus.PENDING,
                replica.getStatus()
        );

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void markExcessReplicaCleaned_shouldReturnWhenReplicaDoesNotExist() {

        // Arrange: configure a valid parent object for finalization.
        givenActiveParentForFinalization();

        // Successfully lock the parent and logical chunk.
        givenParentAndChunkLocks();

        // The replica was already removed from the database.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.empty());

        // Act: attempt to finalize cleanup.
        assertDoesNotThrow(
                () -> metadataService.markExcessReplicaCleaned(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        LEASE_TOKEN
                )
        );

        // There is nothing left to update.
        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // EXCESS REPLICA CLEANUP LEASE RELEASE TESTS
    // =========================================================

    @Test
    void releaseExcessReplicaCleanup_shouldReleaseOwnedLease() {

        // Arrange: create a replica with an active cleanup lease.
        ObjectChunkReplica replica = availableReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        /*
         * The release operation must lock:
         *
         * 1. Parent object.
         * 2. Logical chunk.
         * 3. Individual replica.
         *
         * Unlike finalization, release does not require ACTIVE status.
         */
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: release the cleanup lease.
        metadataService.releaseExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The lease should be cleared.
        assertNull(replica.getCleanupLeaseToken());
        assertNull(replica.getCleanupLeaseUntil());

        // Releasing the lease must not change replica availability.
        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                replica.getStatus()
        );

        verify(replicaRepository).saveAndFlush(replica);
    }

    @Test
    void releaseExcessReplicaCleanup_shouldNotReleaseAnotherOwnersLease() {

        // Arrange: another coordinator owns the cleanup lease.
        UUID anotherToken = UUID.randomUUID();

        ObjectChunkReplica replica = availableReplicaWithLease(
                anotherToken,
                futureLease()
        );

        // Simulate the complete locking sequence.
        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: attempt to release using our different token.
        metadataService.releaseExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The other coordinator's lease must remain intact.
        assertEquals(
                anotherToken,
                replica.getCleanupLeaseToken()
        );

        assertNotNull(replica.getCleanupLeaseUntil());

        // No persistence should occur because we do not own the lease.
        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void releaseExcessReplicaCleanup_shouldHandleMissingReplica() {

        // Arrange: successfully lock the parent and logical chunk.
        givenParentAndChunkLocks();

        // The replica no longer exists.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.empty());

        // Act: releasing a nonexistent replica should be harmless.
        assertDoesNotThrow(
                () -> metadataService.releaseExcessReplicaCleanup(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        LEASE_TOKEN
                )
        );

        // There is no replica to update.
        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void releaseExcessReplicaCleanup_shouldIgnoreNullLeaseToken() {

        // Arrange: create a replica with an active cleanup lease.
        ObjectChunkReplica replica = availableReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: a null token must never release an existing lease.
        assertDoesNotThrow(
                () -> metadataService.releaseExcessReplicaCleanup(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        null
                )
        );

        // The original lease must remain intact.
        assertEquals(
                LEASE_TOKEN,
                replica.getCleanupLeaseToken()
        );

        assertNotNull(replica.getCleanupLeaseUntil());

        // The replica must remain AVAILABLE.
        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                replica.getStatus()
        );

        // No database update should occur.
        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // TEST HELPER METHODS
    // =========================================================

    private ObjectChunkReplica availableReplicaWithLease(
            UUID token,
            Instant leaseUntil
    ) {

        // Create the replica using its actual composite identity.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        );

        // Confirm that the physical copy exists.
        replica.markAvailable();

        // Assign the cleanup lease.
        assertTrue(
                replica.tryClaimCleanup(token, leaseUntil)
        );

        return replica;
    }

    private void givenActiveParentForFinalization() {

        /*
         * lockObjectForReplicaFinalization() accepts ACTIVE or
         * DELETING objects.
         *
         * Mockito returns null for an unstubbed enum getter.
         * Explicitly configure ACTIVE so the production helper
         * proceeds to check the deletion lease.
         *
         * The deletion lease getters remain null by default.
         * Therefore, no active deletion lease exists.
         */
        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);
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

        // Simulate the pessimistic database lock returning this replica.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.of(replica));
    }

    private Instant futureLease() {

        // Provide a lease that remains valid during the test.
        return Instant.now().plus(Duration.ofMinutes(10));
    }
}