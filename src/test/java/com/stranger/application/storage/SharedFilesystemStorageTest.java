package com.stranger.application.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests shared filesystem visibility between independent
 * storage-service instances.
 *
 * Each service instance represents a different coordinator.
 * Both instances use the same configured filesystem directory.
 */
class SharedFilesystemStorageTest {

    @TempDir
    Path temporaryDirectory;

    // =========================================================
    // TEST 1: Shared resumable upload-part storage.
    // =========================================================

    @Test
    void shouldAllowAnotherCoordinatorToReadAndDeleteUploadPart()
            throws Exception {

        UUID uploadId = UUID.randomUUID();

        byte[] expectedContent =
                "StoreApp shared upload test".getBytes();

        Path sharedUploadDirectory =
                temporaryDirectory.resolve("shared-uploads");

        // Simulate two independent coordinators.
        PartStorageService coordinatorOne =
                new PartStorageService(
                        sharedUploadDirectory.toString()
                );

        PartStorageService coordinatorTwo =
                new PartStorageService(
                        sharedUploadDirectory.toString()
                );

        // Coordinator 1 writes the upload part.
        coordinatorOne.storePart(
                uploadId,
                1,
                new ByteArrayInputStream(expectedContent)
        );

        // Coordinator 2 must see the uploaded part.
        assertEquals(
                Set.of(1),
                coordinatorTwo.listStoredPartNumbers(uploadId)
        );

        // Coordinator 2 reads the content written by coordinator 1.
        try (InputStream input =
                     coordinatorTwo.loadPart(uploadId, 1).getInputStream()) {

            assertArrayEquals(
                    expectedContent,
                    input.readAllBytes()
            );
        }

        // Coordinator 2 deletes the part.
        coordinatorTwo.deletePart(uploadId, 1);

        // Coordinator 1 must observe the deletion.
        assertEquals(
                Set.of(),
                coordinatorOne.listStoredPartNumbers(uploadId)
        );

        assertThrows(
                NoSuchFileException.class,
                () -> coordinatorOne.loadPart(uploadId, 1)
        );
    }

    // =========================================================
    // TEST 2: Shared LOCAL object storage.
    // =========================================================

    @Test
    void shouldAllowAnotherCoordinatorToReadAndDeleteLocalObject()
            throws Exception {

        UUID objectId = UUID.randomUUID();

        byte[] expectedContent =
                "StoreApp shared local object test".getBytes();

        Path sharedObjectDirectory =
                temporaryDirectory.resolve("shared-objects");

        // Simulate two independent coordinators.
        LocalObjectStorageService coordinatorOne =
                new LocalObjectStorageService(
                        sharedObjectDirectory.toString()
                );

        LocalObjectStorageService coordinatorTwo =
                new LocalObjectStorageService(
                        sharedObjectDirectory.toString()
                );

        // Coordinator 1 stores the object.
        String originalChecksum = coordinatorOne.store(
                objectId,
                new ByteArrayInputStream(expectedContent)
        );

        // Coordinator 2 must calculate the same checksum.
        assertEquals(
                originalChecksum,
                coordinatorTwo.calculateChecksum(objectId)
        );

        // Coordinator 2 reads the stored object.
        try (InputStream input =
                     coordinatorTwo.load(objectId).getInputStream()) {

            assertArrayEquals(
                    expectedContent,
                    input.readAllBytes()
            );
        }

        // Coordinator 2 deletes the object.
        coordinatorTwo.delete(objectId);

        // Coordinator 1 must observe the deletion.
        assertThrows(
                NoSuchFileException.class,
                () -> coordinatorOne.load(objectId)
        );
    }
}