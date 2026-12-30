package com.stranger.application.service;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;

import com.stranger.application.exception.ObjectNotFoundException;

import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadSessionRepository;

import com.stranger.application.storage.LocalObjectStorageService;
import com.stranger.application.storage.PartStorageService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.time.Instant;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests recovery of multipart uploads whose completion operation
 * was interrupted by a coordinator crash.
 *
 * Real temporary filesystem storage is used so that deletion
 * and preservation of upload parts are actually verified.
 */
@ExtendWith(MockitoExtension.class)
class UploadRecoveryServiceTest {

    private static final UUID OBJECT_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OWNER_ID =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final long CHUNK_SIZE = 1024;

    private static final int TOTAL_PARTS = 2;

    private static final String CHECKSUM = "a".repeat(64);

    @Mock
    private UploadSessionRepository sessionRepository;

    @Mock
    private StoredObjectRepository objectRepository;

    @TempDir
    Path temporaryDirectory;

    private Path objectDirectory;

    private Path uploadDirectory;

    private LocalObjectStorageService storageService;

    private PartStorageService partStorageService;

    private UploadRecoveryService recoveryService;

    @BeforeEach
    void setUp() throws IOException {

        // Create isolated filesystem directories for this test.
        objectDirectory = temporaryDirectory.resolve("objects");
        uploadDirectory = temporaryDirectory.resolve("uploads");

        storageService = new LocalObjectStorageService(
                objectDirectory.toString()
        );

        partStorageService = new PartStorageService(
                uploadDirectory.toString()
        );

        // Construct the actual recovery service with mocked repositories.
        recoveryService = new UploadRecoveryService(
                sessionRepository,
                objectRepository,
                storageService
        );
    }

    // =========================================================
    // TEST 1: Recover an interrupted completion.
    // =========================================================

    @Test
    void shouldRecoverExpiredCompletionAndPreserveUploadedParts()
            throws IOException {

        // Arrange.
        Instant currentTime = Instant.now();

        UploadSession session = createCompletingSession(
                currentTime.minusSeconds(60)
        );

        StoredObject object = createUploadingObject();

        when(sessionRepository.findForCompletion(session.getId()))
                .thenReturn(Optional.of(session));

        when(objectRepository.findById(OBJECT_ID))
                .thenReturn(Optional.of(object));

        // Simulate an incomplete final object left by a crashed coordinator.
        storeIncompleteFinalObject();

        // Simulate the original uploaded parts.
        storeOriginalUploadedParts(session.getId());

        // Act.
        boolean recovered = recoveryService.recoverExpiredCompletion(
                session.getId(),
                currentTime
        );

        // Assert: recovery succeeds.
        assertTrue(recovered);

        // The session becomes eligible for completion retry.
        assertEquals(
                UploadStatus.IN_PROGRESS,
                session.getStatus()
        );

        assertNull(session.getCompletionLeaseUntil());

        assertNull(session.getCompletionLeaseToken());

        // The incomplete final object must be removed.
        assertFalse(
                Files.exists(objectPath()),
                "Incomplete final object must be deleted."
        );

        // The original uploaded parts must remain available.
        assertEquals(
                Set.of(1, 2),
                partStorageService.listStoredPartNumbers(session.getId())
        );

        // Verify that the preserved part contents are readable.
        assertEquals(
                "original-part-1",
                readPart(session.getId(), 1)
        );

        assertEquals(
                "original-part-2",
                readPart(session.getId(), 2)
        );

        // The recovered session must be persisted.
        verify(sessionRepository).saveAndFlush(session);
    }

    // =========================================================
    // TEST 2: Do not recover an active completion lease.
    // =========================================================

    @Test
    void shouldNotRecoverCompletionWhenLeaseIsStillActive()
            throws IOException {

        // Arrange.
        Instant currentTime = Instant.now();

        UploadSession session = createCompletingSession(
                currentTime.plusSeconds(300)
        );

        when(sessionRepository.findForCompletion(session.getId()))
                .thenReturn(Optional.of(session));

        // Act.
        boolean recovered = recoveryService.recoverExpiredCompletion(
                session.getId(),
                currentTime
        );

        // Assert.
        assertFalse(recovered);

        assertEquals(
                UploadStatus.COMPLETING,
                session.getStatus()
        );

        verifyNoInteractions(objectRepository);

        verify(sessionRepository, never()).saveAndFlush(any());
    }

    // =========================================================
    // TEST 3: Ignore sessions that are not COMPLETING.
    // =========================================================

    @Test
    void shouldNotRecoverSessionThatIsNotCompleting()
            throws IOException {

        // Arrange: a newly created session is IN_PROGRESS.
        UploadSession session = new UploadSession(
                OBJECT_ID,
                CHUNK_SIZE,
                TOTAL_PARTS,
                Instant.now().plusSeconds(3600)
        );

        when(sessionRepository.findForCompletion(session.getId()))
                .thenReturn(Optional.of(session));

        // Act.
        boolean recovered = recoveryService.recoverExpiredCompletion(
                session.getId(),
                Instant.now()
        );

        // Assert.
        assertFalse(recovered);

        assertEquals(
                UploadStatus.IN_PROGRESS,
                session.getStatus()
        );

        verifyNoInteractions(objectRepository);

        verify(sessionRepository, never()).saveAndFlush(any());
    }

    // =========================================================
    // TEST 4: Never delete an object that is already ACTIVE.
    // =========================================================

    @Test
    void shouldNotDeleteObjectThatIsAlreadyActive()
            throws IOException {

        // Arrange.
        Instant currentTime = Instant.now();

        UploadSession session = createCompletingSession(
                currentTime.minusSeconds(60)
        );

        StoredObject object = createUploadingObject();

        // Simulate another process having completed the object.
        object.markActive(CHECKSUM);

        when(sessionRepository.findForCompletion(session.getId()))
                .thenReturn(Optional.of(session));

        when(objectRepository.findById(OBJECT_ID))
                .thenReturn(Optional.of(object));

        // Create a physical object that must remain untouched.
        storeIncompleteFinalObject();

        // Act.
        boolean recovered = recoveryService.recoverExpiredCompletion(
                session.getId(),
                currentTime
        );

        // Assert.
        assertFalse(recovered);

        assertEquals(
                ObjectStatus.ACTIVE,
                object.getStatus()
        );

        assertTrue(
                Files.exists(objectPath()),
                "An already ACTIVE object's file must not be deleted."
        );

        assertEquals(
                UploadStatus.COMPLETING,
                session.getStatus()
        );

        verify(sessionRepository, never()).saveAndFlush(any());
    }

    // =========================================================
    // TEST 5: Ignore sessions that no longer exist.
    // =========================================================

    @Test
    void shouldReturnFalseWhenUploadSessionDoesNotExist()
            throws IOException {

        UUID uploadId = UUID.randomUUID();

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.empty());

        // Act.
        boolean recovered = recoveryService.recoverExpiredCompletion(
                uploadId,
                Instant.now()
        );

        // Assert.
        assertFalse(recovered);

        verifyNoInteractions(objectRepository);

        verify(sessionRepository, never()).saveAndFlush(any());
    }

    // =========================================================
    // TEST 6: Preserve session state when physical deletion fails.
    // =========================================================

    @Test
    void shouldNotResetSessionWhenIncompleteObjectDeletionFails()
            throws IOException {

        // Arrange.
        Instant currentTime = Instant.now();

        UploadSession session = createCompletingSession(
                currentTime.minusSeconds(60)
        );

        StoredObject object = createUploadingObject();

        when(sessionRepository.findForCompletion(session.getId()))
                .thenReturn(Optional.of(session));

        when(objectRepository.findById(OBJECT_ID))
                .thenReturn(Optional.of(object));

        /*
         * Create a non-empty directory at the actual object path.
         *
         * Files.deleteIfExists() cannot delete a non-empty directory,
         * so the filesystem operation should fail with IOException.
         */
        Files.createDirectories(objectPath());

        Files.writeString(
                objectPath().resolve("keep.txt"),
                "Existing data"
        );

        // Act and assert.
        assertThrows(
                IOException.class,
                () -> recoveryService.recoverExpiredCompletion(
                        session.getId(),
                        currentTime
                )
        );

        // The session must remain recoverable.
        assertEquals(
                UploadStatus.COMPLETING,
                session.getStatus()
        );

        assertEquals(
                currentTime.minusSeconds(60),
                session.getCompletionLeaseUntil()
        );

        // The failed operation must not persist a reset session.
        verify(sessionRepository, never()).saveAndFlush(any());
    }

    // =========================================================
    // TEST 7: Reject a missing associated object.
    // =========================================================

    @Test
    void shouldRejectRecoveryWhenAssociatedObjectDoesNotExist() {

        // Arrange.
        Instant currentTime = Instant.now();

        UploadSession session = createCompletingSession(
                currentTime.minusSeconds(60)
        );

        when(sessionRepository.findForCompletion(session.getId()))
                .thenReturn(Optional.of(session));

        when(objectRepository.findById(OBJECT_ID))
                .thenReturn(Optional.empty());

        // Act and assert.
        assertThrows(
                ObjectNotFoundException.class,
                () -> recoveryService.recoverExpiredCompletion(
                        session.getId(),
                        currentTime
                )
        );

        verify(sessionRepository, never()).saveAndFlush(any());
    }

    // =========================================================
    // HELPER METHODS
    // =========================================================

    /**
     * Creates a session whose completion lease has the supplied expiry.
     */
    private UploadSession createCompletingSession(Instant leaseUntil) {

        UploadSession session = new UploadSession(
                OBJECT_ID,
                CHUNK_SIZE,
                TOTAL_PARTS,
                Instant.now().plusSeconds(3600)
        );

        session.markCompleting(
                UUID.randomUUID(),
                leaseUntil
        );

        return session;
    }

    /**
     * Creates an UPLOADING object using the same UUID referenced
     * by the upload session.
     *
     * StoredObject normally generates its own UUID. We override it
     * here so the entity and physical filesystem path have the same ID.
     */
    private StoredObject createUploadingObject() {

        StoredObject object = new StoredObject(
                "test-upload.bin",
                "application/octet-stream",
                2048,
                OWNER_ID
        );

        // Match the entity ID with the upload session's object ID.
        ReflectionTestUtils.setField(
                object,
                "id",
                OBJECT_ID
        );

        return object;
    }

    /**
     * Creates an incomplete final object in local storage.
     */
    private void storeIncompleteFinalObject() throws IOException {

        try (ByteArrayInputStream input = new ByteArrayInputStream(
                "incomplete-final-object".getBytes(StandardCharsets.UTF_8)
        )) {

            storageService.store(OBJECT_ID, input);
        }
    }

    /**
     * Writes the original multipart data that must survive recovery.
     */
    private void storeOriginalUploadedParts(UUID uploadId)
            throws IOException {

        try (ByteArrayInputStream part1 = new ByteArrayInputStream(
                "original-part-1".getBytes(StandardCharsets.UTF_8)
        )) {

            partStorageService.storePart(uploadId, 1, part1);
        }

        try (ByteArrayInputStream part2 = new ByteArrayInputStream(
                "original-part-2".getBytes(StandardCharsets.UTF_8)
        )) {

            partStorageService.storePart(uploadId, 2, part2);
        }
    }

    /**
     * Reads a preserved upload part from the filesystem.
     */
    private String readPart(UUID uploadId, int partNumber)
            throws IOException {

        try (var input = partStorageService
                .loadPart(uploadId, partNumber)
                .getInputStream()) {

            return new String(
                    input.readAllBytes(),
                    StandardCharsets.UTF_8
            );
        }
    }

    /**
     * Returns the final-object path used by LocalObjectStorageService.
     */
    private Path objectPath() {

        return objectDirectory.resolve(OBJECT_ID.toString());
    }
}