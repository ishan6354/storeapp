package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.*;
import com.stranger.application.exception.UploadCompletionLeaseLostException;
import com.stranger.application.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DistributedChunkMetadataUploadFencingTest {

    @Mock
    private ObjectChunkRepository chunkRepository;

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    @Mock
    private StorageNodeProperties nodeProperties;

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private UploadSessionRepository sessionRepository;

    private DistributedChunkMetadataService metadataService;

    private UploadSession session;

    private UUID uploadId;
    private UUID objectId;

    private UUID oldToken;
    private UUID currentToken;

    @BeforeEach
    void setUp() {

        // Create the object and upload identifiers.
        objectId = UUID.randomUUID();

        // Simulate two different completion attempts.
        oldToken = UUID.randomUUID();
        currentToken = UUID.randomUUID();

        // Create an upload session owned by the newer coordinator.
        session = new UploadSession(
                objectId,
                1024L,
                1,
                Instant.now().plus(Duration.ofHours(1))
        );

        session.markCompleting(
                currentToken,
                Instant.now().plus(Duration.ofMinutes(30))
        );

        uploadId = session.getId();

        // Return the session currently owned by Coordinator B.
        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        metadataService = new DistributedChunkMetadataService(
                chunkRepository,
                replicaRepository,
                eventPublisher,
                nodeProperties,
                objectRepository,
                sessionRepository
        );
    }

    @Test
    void staleCoordinatorCannotPrepareChunkMetadata() {

        assertThrows(
                UploadCompletionLeaseLostException.class,
                () -> metadataService.prepareChunk(
                        uploadId,
                        oldToken,
                        objectId,
                        1,
                        1024L,
                        "a".repeat(64),
                        List.of()
                )
        );

        assertNewOwnerStillHasLease();
        verifyNoMetadataWrites();
    }

    @Test
    void staleCoordinatorCannotMarkReplicaAvailable() {

        assertThrows(
                UploadCompletionLeaseLostException.class,
                () -> metadataService.markReplicaAvailable(
                        uploadId,
                        oldToken,
                        objectId,
                        1,
                        "storage-node-1"
                )
        );

        assertNewOwnerStillHasLease();
        verifyNoMetadataWrites();
    }

    @Test
    void staleCoordinatorCannotMarkReplicaFailed() {

        assertThrows(
                UploadCompletionLeaseLostException.class,
                () -> metadataService.markReplicaFailed(
                        uploadId,
                        oldToken,
                        objectId,
                        1,
                        "storage-node-1"
                )
        );

        assertNewOwnerStillHasLease();
        verifyNoMetadataWrites();
    }

    private void assertNewOwnerStillHasLease() {

        assertEquals(
                UploadStatus.COMPLETING,
                session.getStatus()
        );

        assertEquals(
                currentToken,
                session.getCompletionLeaseToken()
        );

        assertTrue(
                session.getCompletionLeaseUntil().isAfter(Instant.now())
        );
    }

    private void verifyNoMetadataWrites() {

        // The session repository is consulted for ownership validation.
        verify(sessionRepository).findForCompletion(uploadId);

        // A stale token must be rejected before accessing other metadata.
        verifyNoInteractions(
                objectRepository,
                chunkRepository,
                replicaRepository,
                eventPublisher,
                nodeProperties
        );
    }
}