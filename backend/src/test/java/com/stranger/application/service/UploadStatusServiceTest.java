package com.stranger.application.service;

import com.stranger.application.api.dto.ChunkDistributionState;
import com.stranger.application.api.dto.response.ChunkProgressResponse;
import com.stranger.application.api.dto.response.UploadStatusResponse;

import com.stranger.application.config.StorageNodeProperties;

import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;

import com.stranger.application.exception.UploadSessionNotFoundException;

import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UploadStatusServiceTest {

    private static final UUID UPLOAD_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OBJECT_ID =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID OWNER_ID =
            UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final String CHECKSUM = "a".repeat(64);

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

    @Mock
    private UploadSessionService sessionService;

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private UploadPartRepository partRepository;

    @Mock
    private ObjectChunkRepository chunkRepository;

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    private UploadStatusService uploadStatusService;

    @BeforeEach
    void setUp() {

        // Configure the two-node storage cluster.
        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(NODE_1, NODE_2),
                        2
                );

        // Construct the actual service using mocked dependencies.
        uploadStatusService = new UploadStatusService(
                sessionService,
                objectRepository,
                partRepository,
                replicaRepository,
                nodeProperties,
                chunkRepository
        );
    }

    // =========================================================
    // TEST 1: Completed upload after temporary part cleanup.
    // =========================================================

    @Test
    void shouldPreserveCompletedUploadStatusAfterPartCleanup() {

        // Arrange: create a completed upload containing two parts.
        givenOwnedSession(
                UploadStatus.COMPLETED,
                2,
                300
        );

        // The cleanup worker has already deleted all UploadPart records.
        when(partRepository
                .findAllById_UploadIdOrderById_PartNumberAsc(UPLOAD_ID))
                .thenReturn(List.of());

        // Permanent logical chunk metadata still exists.
        ObjectChunk chunk1 = new ObjectChunk(
                OBJECT_ID,
                1,
                100,
                CHECKSUM
        );

        ObjectChunk chunk2 = new ObjectChunk(
                OBJECT_ID,
                2,
                200,
                CHECKSUM
        );

        when(chunkRepository
                .findAllById_ObjectIdOrderById_ChunkNumberAsc(OBJECT_ID))
                .thenReturn(List.of(chunk1, chunk2));

        // Chunk 1 has two available replicas.
        ObjectChunkReplica replica1 = createAvailableReplica(
                1,
                NODE_1.id()
        );

        ObjectChunkReplica replica2 = createAvailableReplica(
                1,
                NODE_2.id()
        );

        // Chunk 2 currently has one available replica.
        ObjectChunkReplica replica3 = createAvailableReplica(
                2,
                NODE_1.id()
        );

        when(replicaRepository.findAllById_ObjectId(OBJECT_ID))
                .thenReturn(List.of(replica1, replica2, replica3));

        // Act.
        UploadStatusResponse response =
                uploadStatusService.getStatus(UPLOAD_ID, OWNER_ID);

        // Assert: completed upload progress survives cleanup.
        assertEquals(UploadStatus.COMPLETED, response.status());

        assertEquals(300, response.totalBytes());
        assertEquals(300, response.receivedBytes());

        assertEquals(2, response.totalParts());
        assertEquals(2, response.receivedParts());

        // Only the first chunk has reached the required replication factor.
        assertEquals(1, response.distributedParts());

        // Verify individual chunk information.
        assertEquals(2, response.chunks().size());

        ChunkProgressResponse firstChunk =
                response.chunks().get(0);

        assertEquals(1, firstChunk.partNumber());
        assertTrue(firstChunk.received());
        assertEquals(100, firstChunk.sizeBytes());

        assertEquals(2, firstChunk.successfulReplicas());

        assertEquals(
                ChunkDistributionState.DISTRIBUTED,
                firstChunk.distributionStatus()
        );

        assertEquals(2, firstChunk.replicas().size());

        ChunkProgressResponse secondChunk =
                response.chunks().get(1);

        assertEquals(2, secondChunk.partNumber());
        assertTrue(secondChunk.received());
        assertEquals(200, secondChunk.sizeBytes());

        assertEquals(1, secondChunk.successfulReplicas());

        assertEquals(
                ChunkDistributionState.WAITING_FOR_DISTRIBUTION,
                secondChunk.distributionStatus()
        );
    }

    // =========================================================
    // TEST 2: In-progress upload still uses UploadPart records.
    // =========================================================

    @Test
    void shouldUseUploadPartRecordsForInProgressUpload() {

        // Arrange: three expected parts, but only two are received.
        givenOwnedSession(
                UploadStatus.IN_PROGRESS,
                3,
                200
        );

        UploadPart part1 = new UploadPart(
                UPLOAD_ID,
                1,
                120,
                CHECKSUM
        );

        UploadPart part3 = new UploadPart(
                UPLOAD_ID,
                3,
                80,
                CHECKSUM
        );

        when(partRepository
                .findAllById_UploadIdOrderById_PartNumberAsc(UPLOAD_ID))
                .thenReturn(List.of(part1, part3));

        when(replicaRepository.findAllById_ObjectId(OBJECT_ID))
                .thenReturn(List.of());

        // Act.
        UploadStatusResponse response =
                uploadStatusService.getStatus(UPLOAD_ID, OWNER_ID);

        // Assert: existing upload-part metadata remains authoritative.
        assertEquals(UploadStatus.IN_PROGRESS, response.status());

        assertEquals(200, response.receivedBytes());
        assertEquals(2, response.receivedParts());
        assertEquals(3, response.totalParts());

        assertTrue(response.chunks().get(0).received());
        assertEquals(120, response.chunks().get(0).sizeBytes());

        assertFalse(response.chunks().get(1).received());

        assertEquals(
                ChunkDistributionState.NOT_UPLOADED,
                response.chunks().get(1).distributionStatus()
        );

        assertTrue(response.chunks().get(2).received());
        assertEquals(80, response.chunks().get(2).sizeBytes());

        // Logical chunk metadata is only needed for completed sessions.
        verifyNoInteractions(chunkRepository);
    }

    // =========================================================
    // TEST 3: Missing logical metadata must not be overstated.
    // =========================================================

    @Test
    void shouldNotCountMissingLogicalChunksAsReceived() {

        // Arrange: the session is marked completed, but one
        // logical chunk is unexpectedly absent.
        givenOwnedSession(
                UploadStatus.COMPLETED,
                2,
                300
        );

        when(partRepository
                .findAllById_UploadIdOrderById_PartNumberAsc(UPLOAD_ID))
                .thenReturn(List.of());

        when(chunkRepository
                .findAllById_ObjectIdOrderById_ChunkNumberAsc(OBJECT_ID))
                .thenReturn(List.of(
                        new ObjectChunk(
                                OBJECT_ID,
                                1,
                                100,
                                CHECKSUM
                        )
                ));

        when(replicaRepository.findAllById_ObjectId(OBJECT_ID))
                .thenReturn(List.of());

        // Act.
        UploadStatusResponse response =
                uploadStatusService.getStatus(UPLOAD_ID, OWNER_ID);

        // Assert: the service must not invent information
        // for a missing logical chunk.
        assertEquals(1, response.receivedParts());
        assertEquals(100, response.receivedBytes());

        assertTrue(response.chunks().get(0).received());

        assertFalse(response.chunks().get(1).received());

        assertEquals(
                ChunkDistributionState.NOT_UPLOADED,
                response.chunks().get(1).distributionStatus()
        );
    }

    // =========================================================
    // TEST 4: Completed chunk size comes from permanent metadata.
    // =========================================================

    @Test
    void shouldUseLogicalChunkSizeForCompletedUpload() {

        // Arrange.
        givenOwnedSession(
                UploadStatus.COMPLETED,
                1,
                150
        );

        // The original temporary part record has been deleted.
        when(partRepository
                .findAllById_UploadIdOrderById_PartNumberAsc(UPLOAD_ID))
                .thenReturn(List.of());

        // The permanent logical chunk contains the original size.
        when(chunkRepository
                .findAllById_ObjectIdOrderById_ChunkNumberAsc(OBJECT_ID))
                .thenReturn(List.of(
                        new ObjectChunk(
                                OBJECT_ID,
                                1,
                                150,
                                CHECKSUM
                        )
                ));

        when(replicaRepository.findAllById_ObjectId(OBJECT_ID))
                .thenReturn(List.of());

        // Act.
        UploadStatusResponse response =
                uploadStatusService.getStatus(UPLOAD_ID, OWNER_ID);

        // Assert.
        ChunkProgressResponse chunk = response.chunks().get(0);

        assertEquals(150, chunk.sizeBytes());
        assertEquals(150, response.receivedBytes());
        assertEquals(1, response.receivedParts());
    }

    // =========================================================
    // TEST 5: Ownership must be checked before reading metadata.
    // =========================================================

    @Test
    void shouldRejectStatusRequestForUnavailableUploadSession() {

        // Arrange: the session service rejects the requested session.
        when(sessionService.getOwnedUploadSession(
                UPLOAD_ID,
                OWNER_ID
        )).thenThrow(new UploadSessionNotFoundException(UPLOAD_ID));

        // Act and assert.
        assertThrows(
                UploadSessionNotFoundException.class,
                () -> uploadStatusService.getStatus(
                        UPLOAD_ID,
                        OWNER_ID
                )
        );

        // No object, part, chunk or replica information should be queried.
        verifyNoInteractions(
                objectRepository,
                partRepository,
                chunkRepository,
                replicaRepository
        );
    }

    // =========================================================
    // HELPER METHODS
    // =========================================================

    /**
     * Creates a mocked upload session and its associated object.
     *
     * The session service is responsible for enforcing ownership.
     */
    private void givenOwnedSession(
            UploadStatus status,
            int totalParts,
            long totalBytes
    ) {

        UploadSession session = mock(UploadSession.class);

        when(sessionService.getOwnedUploadSession(
                UPLOAD_ID,
                OWNER_ID
        )).thenReturn(session);

        when(session.getId())
                .thenReturn(UPLOAD_ID);

        when(session.getObjectId())
                .thenReturn(OBJECT_ID);

        when(session.getStatus())
                .thenReturn(status);

        when(session.getTotalParts())
                .thenReturn(totalParts);

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getSizeBytes())
                .thenReturn(totalBytes);

        when(objectRepository.findByIdAndOwnerId(
                OBJECT_ID,
                OWNER_ID
        )).thenReturn(Optional.of(storedObject));
    }

    /**
     * Creates an available replica for a specific logical chunk.
     */
    private ObjectChunkReplica createAvailableReplica(
            int chunkNumber,
            String nodeId
    ) {

        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                chunkNumber,
                nodeId
        );

        // A newly constructed replica starts as PENDING.
        // Mark it AVAILABLE for this test.
        replica.markAvailable();

        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                replica.getStatus()
        );

        return replica;
    }
}