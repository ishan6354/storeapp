package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;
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
class DistributedChunkMetadataServiceCorruptCleanupReleaseTest {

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

    // Represents the parent object returned by the locking query.
    @Mock
    private StoredObject storedObject;

    // Represents the logical chunk returned by the locking query.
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
    // 1. SUCCESSFUL CORRUPT CLEANUP LEASE RELEASE
    // =========================================================

    @Test
    void releaseCorruptReplicaCleanup_shouldReleaseOwnedLease() {

        // Arrange: create a CORRUPT replica with an active cleanup lease.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                futureLease()
        );

        // Simulate successfully locking the parent and logical chunk.
        givenParentAndChunkLocks();

        // Simulate successfully locking the individual replica.
        givenLockedReplica(replica);

        // Act: release the cleanup lease.
        boolean released = metadataService.releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The current coordinator should successfully release its lease.
        assertTrue(released);

        // Both cleanup lease fields must be cleared.
        assertNull(replica.getCleanupLeaseToken());
        assertNull(replica.getCleanupLeaseUntil());

        // Releasing ownership must not change the CORRUPT status.
        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                replica.getStatus()
        );

        // Persist the released lease.
        verify(replicaRepository).saveAndFlush(replica);
    }

    // =========================================================
    // 2. ANOTHER COORDINATOR OWNS THE CLEANUP LEASE
    // =========================================================

    @Test
    void releaseCorruptReplicaCleanup_shouldNotReleaseAnotherOwnersLease() {

        // Arrange: assign the cleanup lease to another coordinator.
        UUID anotherToken = UUID.randomUUID();

        ObjectChunkReplica replica = corruptReplicaWithLease(
                anotherToken,
                futureLease()
        );

        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: attempt to release using our different token.
        boolean released = metadataService.releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The release must be rejected.
        assertFalse(released);

        // The original coordinator's token must remain unchanged.
        assertEquals(
                anotherToken,
                replica.getCleanupLeaseToken()
        );

        // Its lease expiration must also remain unchanged.
        assertNotNull(replica.getCleanupLeaseUntil());

        // The replica must remain CORRUPT.
        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                replica.getStatus()
        );

        // No database update should occur.
        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // 3. EXPIRED LEASE WITH MATCHING TOKEN
    // =========================================================

    @Test
    void releaseCorruptReplicaCleanup_shouldReleaseExpiredOwnedLease() {

        /*
         * An expired cleanup lease cannot authorize physical-cleanup
         * finalization.
         *
         * However, its original owner must still be able to release it.
         *
         * This allows abandoned ownership information to be cleared
         * without permitting another coordinator's lease to be removed.
         */

        // Arrange: create a replica with an expired cleanup lease.
        ObjectChunkReplica replica = corruptReplicaWithLease(
                LEASE_TOKEN,
                Instant.now().minusSeconds(60)
        );

        givenParentAndChunkLocks();
        givenLockedReplica(replica);

        // Act: release the expired lease using its matching token.
        boolean released = metadataService.releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Matching ownership is sufficient for lease release.
        assertTrue(released);

        // The expired lease must now be cleared.
        assertNull(replica.getCleanupLeaseToken());
        assertNull(replica.getCleanupLeaseUntil());

        // Replica status must remain unchanged.
        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                replica.getStatus()
        );

        verify(replicaRepository).saveAndFlush(replica);
    }

    // =========================================================
    // 4. NULL OWNERSHIP TOKEN
    // =========================================================

    @Test
    void releaseCorruptReplicaCleanup_shouldRejectNullLeaseToken() {

        /*
         * The production method validates the token before accessing
         * any repositories.
         *
         * Therefore, no database locking query should be executed.
         */

        // Act: attempt to release a lease without an ownership token.
        boolean released = metadataService.releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                null
        );

        // A null token must never be accepted.
        assertFalse(released);

        // No repository should be accessed.
        verifyNoInteractions(
                objectRepository,
                chunkRepository,
                replicaRepository
        );
    }

    // =========================================================
    // 5. PARENT OBJECT DOES NOT EXIST
    // =========================================================

    @Test
    void releaseCorruptReplicaCleanup_shouldReturnFalseWhenParentIsMissing() {

        // Arrange: the parent object no longer exists.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.empty());

        // Act: attempt to release the cleanup lease.
        boolean released = metadataService.releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The operation cannot continue without the parent.
        assertFalse(released);

        // Chunk and replica repositories must not be accessed.
        verifyNoInteractions(
                chunkRepository,
                replicaRepository
        );
    }

    // =========================================================
    // 6. LOGICAL CHUNK DOES NOT EXIST
    // =========================================================

    @Test
    void releaseCorruptReplicaCleanup_shouldReturnFalseWhenChunkIsMissing() {

        // Arrange: successfully lock the parent object.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        // The logical chunk no longer exists.
        when(chunkRepository.findForRepair(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(Optional.empty());

        // Act: attempt to release the cleanup lease.
        boolean released = metadataService.releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The operation cannot continue without the logical chunk.
        assertFalse(released);

        // The replica repository must not be accessed.
        verifyNoInteractions(replicaRepository);
    }

    // =========================================================
    // 7. REPLICA DOES NOT EXIST
    // =========================================================

    @Test
    void releaseCorruptReplicaCleanup_shouldReturnFalseWhenReplicaIsMissing() {

        // Arrange: successfully lock the parent and logical chunk.
        givenParentAndChunkLocks();

        // The individual replica no longer exists.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.empty());

        // Act: attempt to release the cleanup lease.
        boolean released = metadataService.releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Nothing can be released because the replica is missing.
        assertFalse(released);

        // No replica metadata should be persisted.
        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    // =========================================================
    // TEST HELPER METHODS
    // =========================================================

    private ObjectChunkReplica corruptReplicaWithLease(
            UUID token,
            Instant leaseUntil
    ) {

        // Create a replica using its actual composite identity.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        );

        // Simulate integrity verification identifying corruption.
        replica.markCorrupt();

        // Assign the cleanup lease to the specified coordinator.
        assertTrue(
                replica.tryClaimCleanup(token, leaseUntil)
        );

        return replica;
    }

    private void givenParentAndChunkLocks() {

        // Simulate successfully locking the parent object.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        // Simulate successfully locking the logical chunk.
        when(chunkRepository.findForRepair(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(Optional.of(logicalChunk));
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