package com.stranger.application.service;


import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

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
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DistributedChunkMetadataServiceExcessCleanupTest {

    private static final UUID OBJECT_ID = UUID.fromString(
            "8e3e1ab6-efac-46c4-8423-37f2376ad43b"
    );

    private static final int CHUNK_NUMBER = 1;

    private static final int REPLICATION_FACTOR = 2;

    private static final String NODE_1 = "storage-node-1";
    private static final String NODE_2 = "storage-node-2";
    private static final String NODE_3 = "storage-node-3";

    private static final Set<String> HEALTHY_NODES =
            Set.of(NODE_1, NODE_2, NODE_3);

    private static final Set<String> PREFERRED_NODES =
            Set.of(NODE_1, NODE_2);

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

    private DistributedChunkMetadataService metadataService;

    @BeforeEach
    void setUp() {

        // Configure the same three-node cluster used by StoreApp.
        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(
                                new StorageNodeProperties.Node(
                                        NODE_1,
                                        "http://localhost:8081"
                                ),
                                new StorageNodeProperties.Node(
                                        NODE_2,
                                        "http://localhost:8082"
                                ),
                                new StorageNodeProperties.Node(
                                        NODE_3,
                                        "http://localhost:8083"
                                )
                        ),
                        REPLICATION_FACTOR
                );

        // Construct the actual metadata service with mocked repositories.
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

    @Test
    void claimExcessReplicaCleanup_shouldClaimNonPreferredReplica() {

        // Arrange: lock an ACTIVE parent object and its logical chunk.
        givenActiveObjectAndChunk();

        // Create three AVAILABLE physical replicas.
        ObjectChunkReplica node1 = availableReplica(NODE_1);
        ObjectChunkReplica node2 = availableReplica(NODE_2);
        ObjectChunkReplica node3 = availableReplica(NODE_3);

        // Node 3 is the non-preferred candidate.
        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3
        )).thenReturn(Optional.of(node3));

        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(node1, node2, node3));

        Instant leaseUntil = Instant.now().plus(Duration.ofMinutes(10));

        // Act: claim Node 3 for excess-replica cleanup.
        Optional<UUID> result = metadataService.claimExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                leaseUntil
        );

        // Assert: the claim succeeds with a unique ownership token.
        assertTrue(result.isPresent());

        UUID leaseToken = result.orElseThrow();

        assertEquals(
                leaseToken,
                node3.getCleanupLeaseToken()
        );

        assertEquals(
                leaseUntil,
                node3.getCleanupLeaseUntil()
        );

        // Confirm that the claimed replica was persisted.
        verify(replicaRepository).saveAndFlush(node3);
    }

    @Test
    void claimExcessReplicaCleanup_shouldRejectPreferredNode() {

        // Arrange: configure an ACTIVE object and existing logical chunk.
        givenActiveObjectAndChunk();

        // Node 1 is preferred, so it must never be selected for cleanup.
        ObjectChunkReplica node1 = availableReplica(NODE_1);

        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_1
        )).thenReturn(Optional.of(node1));

        // Act: attempt to remove Node 1.
        Optional<UUID> result = metadataService.claimExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_1,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                futureLease()
        );

        // Assert: preferred replicas cannot be removed.
        assertTrue(result.isEmpty());

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void claimExcessReplicaCleanup_shouldRejectWhenPreferredReplicaIsMissing() {

        // Arrange: configure an ACTIVE object and logical chunk.
        givenActiveObjectAndChunk();

        ObjectChunkReplica node1 = availableReplica(NODE_1);
        ObjectChunkReplica node3 = availableReplica(NODE_3);

        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3
        )).thenReturn(Optional.of(node3));

        // Node 2 has no AVAILABLE replica.
        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(node1, node3));

        // Act: attempt cleanup.
        Optional<UUID> result = metadataService.claimExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                futureLease()
        );

        // Assert: cleanup is rejected because Node 2 is missing.
        assertTrue(result.isEmpty());

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void claimExcessReplicaCleanup_shouldRejectWhenAnotherCleanupIsActive() {

        // Arrange: configure an ACTIVE object and logical chunk.
        givenActiveObjectAndChunk();

        ObjectChunkReplica node1 = availableReplica(NODE_1);
        ObjectChunkReplica node2 = availableReplica(NODE_2);
        ObjectChunkReplica node3 = availableReplica(NODE_3);

        // Simulate another worker owning Node 2's cleanup lease.
        assertTrue(
                node2.tryClaimCleanup(
                        UUID.randomUUID(),
                        futureLease()
                )
        );

        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3
        )).thenReturn(Optional.of(node3));

        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(node1, node2, node3));

        // Act: attempt to claim Node 3 simultaneously.
        Optional<UUID> result = metadataService.claimExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                futureLease()
        );

        // Assert: only one excess cleanup may own the chunk at a time.
        assertTrue(result.isEmpty());

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void claimExcessReplicaCleanup_shouldRejectActiveVerification() {

        // Arrange: configure an ACTIVE object and logical chunk.
        givenActiveObjectAndChunk();

        ObjectChunkReplica node1 = availableReplica(NODE_1);
        ObjectChunkReplica node2 = availableReplica(NODE_2);
        ObjectChunkReplica node3 = availableReplica(NODE_3);

        // Simulate an integrity-verification operation on Node 3.
        node3.claimVerification(
                UUID.randomUUID(),
                futureLease()
        );

        when(replicaRepository.findForRepairUpdate(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3
        )).thenReturn(Optional.of(node3));

        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(node1, node2, node3));

        // Act: try to claim the replica for cleanup.
        Optional<UUID> result = metadataService.claimExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                futureLease()
        );

        // Assert: cleanup must not interfere with verification.
        assertTrue(result.isEmpty());

        verify(replicaRepository, never())
                .saveAndFlush(any(ObjectChunkReplica.class));
    }

    @Test
    void claimExcessReplicaCleanup_shouldRejectInactiveObject() {

        // Arrange: object deletion has already started.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.DELETING);

        // Act: attempt to claim an excess replica.
        Optional<UUID> result = metadataService.claimExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                futureLease()
        );

        // Assert: no new cleanup operation may begin.
        assertTrue(result.isEmpty());

        verifyNoInteractions(chunkRepository);
        verifyNoInteractions(replicaRepository);
    }

    @Test
    void claimExcessReplicaCleanup_shouldRejectExpiredLease() {

        // Arrange: the parent object is still ACTIVE.
        givenActiveObject();

        Instant expiredLease = Instant.now().minusSeconds(60);

        // Act and assert: an expired lease must be rejected.
        assertThrows(
                IllegalArgumentException.class,
                () -> metadataService.claimExcessReplicaCleanup(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_3,
                        HEALTHY_NODES,
                        PREFERRED_NODES,
                        REPLICATION_FACTOR,
                        expiredLease
                )
        );

        // No chunk or replica lock should be requested.
        verifyNoInteractions(chunkRepository);
        verifyNoInteractions(replicaRepository);
    }

    @Test
    void claimExcessReplicaCleanup_shouldRejectWhenLogicalChunkIsMissing() {

        // Arrange: the parent object exists and is ACTIVE.
        givenActiveObject();

        // Simulate the logical chunk no longer existing.
        when(chunkRepository.findForRepair(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(Optional.empty());

        // Act: attempt cleanup.
        Optional<UUID> result = metadataService.claimExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                futureLease()
        );

        // Assert: cleanup cannot proceed without the logical chunk.
        assertTrue(result.isEmpty());

        verifyNoInteractions(replicaRepository);
    }

    // ---------------------------------------------------------
    // Test helper methods
    // ---------------------------------------------------------

    private void givenActiveObject() {

        // Simulate the parent-object lock returning an ACTIVE object.
        when(objectRepository.findForDeletion(OBJECT_ID))
                .thenReturn(Optional.of(storedObject));

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);
    }

    private void givenActiveObjectAndChunk() {

        // Configure the parent object first.
        givenActiveObject();

        // Simulate acquiring the logical chunk's database lock.
        when(chunkRepository.findForRepair(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(Optional.of(mock(ObjectChunk.class)));
    }

    private ObjectChunkReplica availableReplica(String nodeId) {

        // Create a replica with its actual composite database identity.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                nodeId
        );

        // Mark the physical copy as successfully stored.
        replica.markAvailable();

        return replica;
    }

    private Instant futureLease() {

        // Provide a cleanup lease that remains valid during the test.
        return Instant.now().plus(Duration.ofMinutes(10));
    }
}