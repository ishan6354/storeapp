package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies recovery of replica repair operations abandoned
 * when a coordinator crashes.
 *
 * Tests cover:
 *
 * 1. Recovery of expired repair leases.
 * 2. Protection of active repair leases.
 * 3. Protection of leases renewed by another coordinator.
 * 4. Validation of batch sizes.
 * 5. Recovery of PENDING replicas with NULL leases on completed
 *    distributed objects.
 * 6. Protection of replicas belonging to objects still uploading.
 */
@ExtendWith(MockitoExtension.class)
class DistributedChunkMetadataRecoveryTest {

    private static final UUID OBJECT_ID = UUID.randomUUID();

    private static final UUID OLD_LEASE_TOKEN = UUID.randomUUID();

    private static final UUID NEW_LEASE_TOKEN = UUID.randomUUID();

    private static final int CHUNK_NUMBER = 1;

    private static final String NODE_ID = "storage-node-1";

    private static final int BATCH_SIZE = 50;

    @Mock
    private ObjectChunkRepository chunkRepository;

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private ApplicationEventPublisher applicationEventPublisher;

    @Mock
    private StorageNodeProperties nodeProperties;

    @Mock
    private StoredObjectRepository objectRepository;

    private DistributedChunkMetadataService metadataService;

    @BeforeEach
    void setUp() {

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
    // TEST 1: Recover an expired repair claim.
    // =========================================================

    @Test
    void shouldRecoverExpiredPendingRepairClaim() {

        // Create a PENDING replica with an expired repair lease.
        ObjectChunkReplica replica = createReplica(
                Instant.now().minusSeconds(120),
                OLD_LEASE_TOKEN
        );

        // The repository identifies this abandoned replica.
        stubCandidateQuery(replica);

        // Only completed distributed objects are eligible.
        stubActiveDistributedObject();

        // Simulate successfully acquiring the replica lock.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.of(replica));

        // Execute recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(
                BATCH_SIZE
        );

        // Verify that the replica was recovered.
        assertEquals(1, recovered);

        assertEquals(
                ChunkReplicaStatus.FAILED,
                replica.getStatus()
        );

        // Recovery must release the expired lease.
        assertNull(replica.getRepairLeaseUntil());
        assertNull(replica.getRepairLeaseToken());

        verify(replicaRepository).save(replica);
        verify(replicaRepository).flush();
    }

    // =========================================================
    // TEST 2: Do not recover an active repair claim.
    // =========================================================

    @Test
    void shouldPreserveRepairClaimWithActiveLease() {

        // Create a replica whose lease is still valid.
        ObjectChunkReplica replica = createReplica(
                Instant.now().plusSeconds(600),
                OLD_LEASE_TOKEN
        );

        /*
         * Simulate a candidate returned by an earlier query.
         * The lease might have been renewed before the lock was acquired.
         */
        stubCandidateQuery(replica);

        stubActiveDistributedObject();

        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.of(replica));

        // Execute recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(
                BATCH_SIZE
        );

        // The active lease must remain untouched.
        assertEquals(0, recovered);

        assertEquals(
                ChunkReplicaStatus.PENDING,
                replica.getStatus()
        );

        assertEquals(
                OLD_LEASE_TOKEN,
                replica.getRepairLeaseToken()
        );

        assertNotNull(replica.getRepairLeaseUntil());

        verify(replicaRepository, never()).save(any());
    }

    // =========================================================
    // TEST 3: Respect another coordinator's renewed lease.
    // =========================================================

    @Test
    void shouldNotRecoverLeaseRenewedByAnotherCoordinator() {

        // The initial candidate had an expired lease.
        ObjectChunkReplica oldReplica = createReplica(
                Instant.now().minusSeconds(120),
                OLD_LEASE_TOKEN
        );

        // After the database lock is acquired, the renewed lease is visible.
        ObjectChunkReplica renewedReplica = createReplica(
                Instant.now().plusSeconds(600),
                NEW_LEASE_TOKEN
        );

        stubCandidateQuery(oldReplica);

        stubActiveDistributedObject();

        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.of(renewedReplica));

        // Execute recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(
                BATCH_SIZE
        );

        // Another coordinator still owns this repair.
        assertEquals(0, recovered);

        assertEquals(
                ChunkReplicaStatus.PENDING,
                renewedReplica.getStatus()
        );

        assertEquals(
                NEW_LEASE_TOKEN,
                renewedReplica.getRepairLeaseToken()
        );

        verify(replicaRepository, never()).save(any());
    }

    // =========================================================
    // TEST 4: Reject invalid batch sizes.
    // =========================================================

    @Test
    void shouldRejectInvalidBatchSize() {

        assertThrows(
                IllegalArgumentException.class,
                () -> metadataService.recoverExpiredRepairClaims(0)
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> metadataService.recoverExpiredRepairClaims(-1)
        );

        // Invalid input must not initiate repository operations.
        verifyNoInteractions(replicaRepository);
    }

    // =========================================================
    // TEST 5: Recover a PENDING replica with a NULL lease.
    // =========================================================

    @Test
    void shouldRecoverPendingReplicaWithNullLeaseOnActiveDistributedObject() {

        /*
         * The ordinary constructor creates a PENDING replica
         * without a repair lease.
         *
         * This represents an abandoned initial replica record.
         */
        ObjectChunkReplica replica = createPendingReplicaWithoutLease();

        assertEquals(
                ChunkReplicaStatus.PENDING,
                replica.getStatus()
        );

        assertNull(replica.getRepairLeaseUntil());
        assertNull(replica.getRepairLeaseToken());

        // The repository finds the abandoned candidate.
        stubCandidateQuery(replica);

        // Its parent object has already completed distributed upload.
        stubActiveDistributedObject();

        // Simulate acquiring the replica lock.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.of(replica));

        // Execute recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(
                BATCH_SIZE
        );

        // The abandoned replica must now be eligible for another repair.
        assertEquals(1, recovered);

        assertEquals(
                ChunkReplicaStatus.FAILED,
                replica.getStatus()
        );

        // The replica must not retain a stale lease.
        assertNull(replica.getRepairLeaseUntil());
        assertNull(replica.getRepairLeaseToken());

        verify(replicaRepository).save(replica);
        verify(replicaRepository).flush();
    }

    // =========================================================
    // TEST 6: Do not recover a replica while its object uploads.
    // =========================================================

    @Test
    void shouldNotRecoverNullLeaseReplicaWhenObjectIsStillUploading() {

        // Create an ordinary PENDING replica without a repair lease.
        ObjectChunkReplica replica = createPendingReplicaWithoutLease();

        stubCandidateQuery(replica);

        /*
         * The object has not completed its upload.
         *
         * A NULL lease does not prove that the original storage
         * operation has been abandoned.
         */
        StoredObject uploadingObject = createUploadingDistributedObject();

        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(uploadingObject));

        // Execute recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(
                BATCH_SIZE
        );

        // No recovery should occur.
        assertEquals(0, recovered);

        assertEquals(
                ObjectStatus.UPLOADING,
                uploadingObject.getStatus()
        );

        assertEquals(
                ChunkReplicaStatus.PENDING,
                replica.getStatus()
        );

        assertNull(replica.getRepairLeaseUntil());

        /*
         * Recovery must stop after checking the parent object.
         *
         * It must not acquire the chunk or replica locks.
         */
        verifyNoInteractions(chunkRepository);

        verify(replicaRepository, never()).findForRepairUpdate(
                any(UUID.class),
                anyInt(),
                anyString()
        );

        verify(replicaRepository, never()).save(any());

        verify(replicaRepository).flush();
    }

    // =========================================================
    // TEST FIXTURES
    // =========================================================

    /**
     * Configures the initial query to return one abandoned candidate.
     */
    private void stubCandidateQuery(ObjectChunkReplica candidate) {

        when(replicaRepository.findAbandonedPendingReplicas(
                any(Instant.class),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(candidate));
    }

    /**
     * Configures an ACTIVE DISTRIBUTED parent object and
     * an existing logical chunk.
     *
     * The service must acquire the object and chunk locks
     * before locking the physical replica.
     */
    private void stubActiveDistributedObject() {

        StoredObject activeObject = createActiveDistributedObject();

        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(activeObject));

        when(chunkRepository.findForRepair(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(Optional.of(mock(ObjectChunk.class)));
    }

    /**
     * Creates a completed distributed object.
     */
    private StoredObject createActiveDistributedObject() {

        StoredObject object = new StoredObject(
                "recovery-test.bin",
                "application/octet-stream",
                100L,
                UUID.randomUUID(),
                StorageMode.DISTRIBUTED
        );

        // Keep the entity identifier consistent with the test replica.
        ReflectionTestUtils.setField(
                object,
                "id",
                OBJECT_ID
        );

        // A valid SHA-256 checksum is required to activate the object.
        object.markDistributedActive("a".repeat(64));

        return object;
    }

    /**
     * Creates a distributed object that is still being uploaded.
     *
     * Newly created StoredObject instances start in UPLOADING state.
     */
    private StoredObject createUploadingDistributedObject() {

        StoredObject object = new StoredObject(
                "recovery-test.bin",
                "application/octet-stream",
                100L,
                UUID.randomUUID(),
                StorageMode.DISTRIBUTED
        );

        ReflectionTestUtils.setField(
                object,
                "id",
                OBJECT_ID
        );

        return object;
    }

    /**
     * Creates an ordinary PENDING replica without a repair lease.
     */
    private ObjectChunkReplica createPendingReplicaWithoutLease() {

        return new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        );
    }

    /**
     * Creates a PENDING replica with a specified repair lease.
     */
    private ObjectChunkReplica createReplica(
            Instant leaseUntil,
            UUID leaseToken
    ) {

        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        );

        replica.markRepairPending(
                leaseUntil,
                leaseToken
        );

        return replica;
    }
}