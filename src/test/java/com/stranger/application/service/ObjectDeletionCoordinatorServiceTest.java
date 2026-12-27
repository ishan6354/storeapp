package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;

import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;


/**
 * Tests database-backed ownership of object deletion.
 *
 * These tests verify:
 *
 * - Acquiring deletion leases.
 * - Preventing competing coordinators from acquiring ownership.
 * - Recovering expired leases.
 * - Preventing stale coordinators from modifying newer leases.
 * - Completing deletion only when ownership is valid.
 *
 * PostgreSQL is mocked here. Actual database locking will be
 * verified separately through integration tests.
 */
@ExtendWith(MockitoExtension.class)
class ObjectDeletionCoordinatorServiceTest {

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private RagObjectDeletionService ragObjectDeletionService;


    private ObjectDeletionCoordinatorService coordinatorService;

    private StoredObject object;

    private UUID objectId;

    private static final long LEASE_MINUTES = 30;


    @BeforeEach
    void setUp() {

        // Construct the service using mocked repositories.
        coordinatorService = new ObjectDeletionCoordinatorService(
                objectRepository,
                replicaRepository,
                ragObjectDeletionService
        );


        // Set the deletion lease duration for this unit test.
        ReflectionTestUtils.setField(
                coordinatorService,
                "deletionLeaseMinutes",
                LEASE_MINUTES
        );

        // Create a real ACTIVE object for the tests.
        object = createActiveObject();

        objectId = object.getId();

        /*
         * Repository stubbing is intentionally performed
         * separately inside each test.
         *
         * This prevents Mockito unnecessary-stubbing errors
         * when a test uses a different object or doesn't
         * need the repository to return an existing object.
         */
    }


    /**
     * Configures the repository to return the existing test object.
     *
     * Call this helper only in tests that need the repository
     * to return this object.
     */
    private void stubExistingObject() {

        when(objectRepository.findForDeletion(objectId))
                .thenReturn(Optional.of(object));
    }


    // ============================================================
    // 1. OBJECT DOES NOT EXIST
    // ============================================================

    @Test
    void shouldRejectDeletionWhenObjectDoesNotExist() {

        when(objectRepository.findForDeletion(objectId))
                .thenReturn(Optional.empty());

        assertThrows(
                ObjectNotFoundException.class,
                () -> coordinatorService.beginDeletion(objectId)
        );

        verifyNoInteractions(replicaRepository);
    }


    // ============================================================
    // 2. OBJECT IS STILL UPLOADING
    // ============================================================

    @Test
    void shouldRejectDeletionWhenObjectIsUploading() {

        StoredObject uploadingObject = new StoredObject(
                "video.mp4",
                "video/mp4",
                1024,
                UUID.randomUUID()
        );

        when(objectRepository.findForDeletion(uploadingObject.getId()))
                .thenReturn(Optional.of(uploadingObject));

        assertThrows(
                ObjectStateConflictException.class,
                () -> coordinatorService.beginDeletion(
                        uploadingObject.getId()
                )
        );

        // No deletion lease should be acquired.
        assertNull(uploadingObject.getDeletionLeaseToken());

        verifyNoInteractions(replicaRepository);
    }


    // ============================================================
    // 3. ANOTHER COORDINATOR OWNS AN ACTIVE LEASE
    // ============================================================

    @Test
    void shouldNotAcquireLeaseWhenAnotherCoordinatorOwnsIt() {

        stubExistingObject();

        UUID existingToken = UUID.randomUUID();

        object.markDeleting();

        // Simulate another coordinator's unexpired lease.
        object.claimDeletion(
                existingToken,
                Instant.now().plusSeconds(600)
        );

        Optional<UUID> result =
                coordinatorService.beginDeletion(objectId);

        assertTrue(result.isEmpty());

        // The original coordinator must retain ownership.
        assertEquals(
                existingToken,
                object.getDeletionLeaseToken()
        );

        verifyNoInteractions(replicaRepository);
    }


    // ============================================================
    // 4. ACTIVE REPLICA OPERATIONS
    // ============================================================

    @Test
    void shouldDeferDeletionWhileReplicaOperationsAreActive() {

        stubExistingObject();

        when(replicaRepository.existsActiveReplicaOperationsForObject(
                objectId
        )).thenReturn(true);

        Optional<UUID> result =
                coordinatorService.beginDeletion(objectId);

        assertTrue(result.isEmpty());

        // The object must remain in DELETING state.
        assertEquals(ObjectStatus.DELETING, object.getStatus());

        // No deletion lease should have been acquired.
        assertNull(object.getDeletionLeaseToken());

        verify(objectRepository, times(1)).saveAndFlush(object);
    }


    // ============================================================
    // 5. SUCCESSFUL LEASE ACQUISITION
    // ============================================================

    @Test
    void shouldAcquireDeletionLeaseWhenNoOperationsAreActive() {

        stubExistingObject();

        when(replicaRepository.existsActiveReplicaOperationsForObject(
                objectId
        )).thenReturn(false);

        Optional<UUID> result =
                coordinatorService.beginDeletion(objectId);

        assertTrue(result.isPresent());

        UUID leaseToken = result.get();

        assertNotNull(leaseToken);

        // The object must enter the DELETING state.
        assertEquals(ObjectStatus.DELETING, object.getStatus());

        // The stored token must match the returned token.
        assertEquals(
                leaseToken,
                object.getDeletionLeaseToken()
        );

        // The lease must expire in the future.
        assertTrue(
                object.getDeletionLeaseUntil().isAfter(Instant.now())
        );

        // The lease must be owned by the returned token.
        assertTrue(
                object.ownsDeletionLease(
                        leaseToken,
                        Instant.now()
                )
        );

        verify(replicaRepository)
                .existsActiveReplicaOperationsForObject(objectId);

        verify(objectRepository, times(2)).saveAndFlush(object);
    }


    // ============================================================
    // 6. RECOVER AN EXPIRED LEASE
    // ============================================================

    @Test
    void shouldAcquireNewLeaseWhenPreviousLeaseHasExpired() {

        stubExistingObject();

        UUID previousToken = UUID.randomUUID();

        object.markDeleting();

        // Simulate an abandoned coordinator.
        object.claimDeletion(
                previousToken,
                Instant.now().minusSeconds(60)
        );

        when(replicaRepository.existsActiveReplicaOperationsForObject(
                objectId
        )).thenReturn(false);

        Optional<UUID> result =
                coordinatorService.beginDeletion(objectId);

        assertTrue(result.isPresent());

        UUID newToken = result.get();

        // The new coordinator must receive a different token.
        assertNotEquals(previousToken, newToken);

        assertEquals(
                newToken,
                object.getDeletionLeaseToken()
        );

        assertTrue(
                object.ownsDeletionLease(newToken, Instant.now())
        );
    }


    // ============================================================
    // 7. REJECT COMPLETION WITH AN INCORRECT TOKEN
    // ============================================================

    @Test
    void shouldRejectCompletionWhenLeaseTokenIsIncorrect() {

        stubExistingObject();

        UUID actualToken = UUID.randomUUID();

        object.markDeleting();

        object.claimDeletion(
                actualToken,
                Instant.now().plusSeconds(600)
        );

        UUID incorrectToken = UUID.randomUUID();

        boolean completed = coordinatorService.completeDeletion(
                objectId,
                incorrectToken
        );

        assertFalse(completed);

        // Physical metadata deletion must not occur.
        verify(objectRepository, never()).delete(any(StoredObject.class));
        verify(objectRepository, never()).flush();
    }


    // ============================================================
    // 8. REJECT COMPLETION AFTER LEASE EXPIRATION
    // ============================================================

    @Test
    void shouldRejectCompletionWhenLeaseHasExpired() {

        stubExistingObject();

        UUID leaseToken = UUID.randomUUID();

        object.markDeleting();

        object.claimDeletion(
                leaseToken,
                Instant.now().minusSeconds(60)
        );

        boolean completed = coordinatorService.completeDeletion(
                objectId,
                leaseToken
        );

        assertFalse(completed);

        verify(objectRepository, never()).delete(any(StoredObject.class));
        verify(objectRepository, never()).flush();
    }


    // ============================================================
    // 9. SUCCESSFUL DELETION COMPLETION
    // ============================================================

    @Test
    void shouldCompleteDeletionWhenCurrentLeaseIsValid() {

        stubExistingObject();

        UUID leaseToken = UUID.randomUUID();

        object.markDeleting();

        object.claimDeletion(
                leaseToken,
                Instant.now().plusSeconds(600)
        );

        when(ragObjectDeletionService.deleteManifestsAfterCleanup(
                object.getOwnerId(),
                objectId
        )).thenReturn(true);

        boolean completed = coordinatorService.completeDeletion(

                objectId,
                leaseToken
        );

        assertTrue(completed);

        verify(ragObjectDeletionService)
                .deleteManifestsAfterCleanup(object.getOwnerId(), objectId);

        verify(objectRepository).delete(object);

        verify(objectRepository).flush();

    }


    // ============================================================
    // 10. STALE COORDINATOR CANNOT RELEASE A NEWER LEASE
    // ============================================================

    @Test
    void shouldNotReleaseLeaseOwnedByAnotherCoordinator() {

        stubExistingObject();

        UUID newerToken = UUID.randomUUID();

        UUID olderToken = UUID.randomUUID();

        object.markDeleting();

        object.claimDeletion(
                newerToken,
                Instant.now().plusSeconds(600)
        );

        boolean released = coordinatorService.releaseDeletion(
                objectId,
                olderToken
        );

        assertFalse(released);

        // The newer coordinator must retain its token.
        assertEquals(
                newerToken,
                object.getDeletionLeaseToken()
        );

        verify(objectRepository, never()).saveAndFlush(object);
    }


    // ============================================================
    // 11. RELEASE CURRENT DELETION LEASE
    // ============================================================

    @Test
    void shouldReleaseLeaseOwnedByCurrentCoordinator() {

        stubExistingObject();

        UUID leaseToken = UUID.randomUUID();

        object.markDeleting();

        object.claimDeletion(
                leaseToken,
                Instant.now().plusSeconds(600)
        );

        boolean released = coordinatorService.releaseDeletion(
                objectId,
                leaseToken
        );

        assertTrue(released);

        assertNull(object.getDeletionLeaseToken());

        assertNull(object.getDeletionLeaseUntil());

        verify(objectRepository).saveAndFlush(object);
    }


    // ============================================================
    // 12. SUCCESSFUL LEASE RENEWAL
    // ============================================================

    @Test
    void shouldRenewLeaseWhenCurrentOwnershipIsValid() {

        stubExistingObject();

        UUID leaseToken = UUID.randomUUID();

        object.markDeleting();

        Instant originalExpiration =
                Instant.now().plusSeconds(300);

        object.claimDeletion(
                leaseToken,
                originalExpiration
        );

        boolean renewed = coordinatorService.renewDeletionLease(
                objectId,
                leaseToken
        );

        assertTrue(renewed);

        // The token must remain unchanged.
        assertEquals(
                leaseToken,
                object.getDeletionLeaseToken()
        );

        // The lease expiration must be extended.
        assertTrue(
                object.getDeletionLeaseUntil()
                        .isAfter(originalExpiration)
        );

        verify(objectRepository).saveAndFlush(object);
    }


    // ============================================================
    // 13. REJECT RENEWAL AFTER LEASE EXPIRATION
    // ============================================================

    @Test
    void shouldRejectRenewalWhenLeaseHasExpired() {

        stubExistingObject();

        UUID leaseToken = UUID.randomUUID();

        object.markDeleting();

        object.claimDeletion(
                leaseToken,
                Instant.now().minusSeconds(60)
        );

        boolean renewed = coordinatorService.renewDeletionLease(
                objectId,
                leaseToken
        );

        assertFalse(renewed);

        verify(objectRepository, never()).saveAndFlush(object);
    }


    // ============================================================
    // 14. INVALID LEASE CONFIGURATION
    // ============================================================

    @Test
    void shouldRejectInvalidLeaseDuration() {

        stubExistingObject();

        ReflectionTestUtils.setField(
                coordinatorService,
                "deletionLeaseMinutes",
                0L
        );

        assertThrows(
                IllegalStateException.class,
                () -> coordinatorService.beginDeletion(objectId)
        );

        verifyNoInteractions(replicaRepository);
    }


    // ============================================================
    // HELPER
    // ============================================================

    /**
     * Creates a real ACTIVE object for testing deletion.
     *
     * A valid 64-character SHA-256 string is supplied because
     * StoredObject.markActive() validates checksum length.
     */
    private StoredObject createActiveObject() {

        StoredObject storedObject = new StoredObject(
                "test-object.bin",
                "application/octet-stream",
                1024,
                UUID.randomUUID()
        );

        storedObject.markActive("a".repeat(64));

        return storedObject;
    }

    @Test
    void shouldNotDeleteObjectWhenQdrantCleanupIsIncomplete() {

        stubExistingObject();

        UUID leaseToken = UUID.randomUUID();

        object.markDeleting();

        object.claimDeletion(
                leaseToken,
                Instant.now().plusSeconds(600)
        );

        when(ragObjectDeletionService.deleteManifestsAfterCleanup(
                object.getOwnerId(),
                objectId
        )).thenReturn(false);

        boolean completed = coordinatorService.completeDeletion(
                objectId,
                leaseToken
        );

        assertFalse(completed);

        verify(ragObjectDeletionService)
                .deleteManifestsAfterCleanup(object.getOwnerId(), objectId);

        // Object metadata must remain because manifest cleanup was incomplete.
        verify(objectRepository, never()).delete(any(StoredObject.class));

        verify(objectRepository, never()).flush();
    }
}