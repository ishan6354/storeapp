package com.stranger.application.storage;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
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

    // =========================================================
    // TEST 3: Shared generated preview storage.
    // =========================================================

    @Test
    void shouldAllowAnotherCoordinatorToReadAndDeleteGeneratedPreview()
            throws Exception {

        UUID previewId = UUID.randomUUID();
        UUID leaseToken = UUID.randomUUID();

        byte[] expectedContent =
                "StoreApp generated preview test".getBytes();

        Path sharedPreviewDirectory =
                temporaryDirectory.resolve("shared-previews");

        AiImagePreviewStorageService coordinatorOne =
                new AiImagePreviewStorageService(
                        sharedPreviewDirectory.toString(),
                        1024 * 1024
                );

        AiImagePreviewStorageService coordinatorTwo =
                new AiImagePreviewStorageService(
                        sharedPreviewDirectory.toString(),
                        1024 * 1024
                );

        // Coordinator 1 stages and publishes the preview.
        AiImagePreviewStorageService.StagedPreview staged =
                coordinatorOne.stage(
                        previewId,
                        leaseToken,
                        new ByteArrayInputStream(expectedContent)
                );

        coordinatorOne.publish(staged);

        // Coordinator 2 must read the same published PNG.
        try (InputStream input =
                     coordinatorTwo.load(previewId).getInputStream()) {

            assertArrayEquals(
                    expectedContent,
                    input.readAllBytes()
            );
        }

        // Coordinator 2 deletes the preview.
        coordinatorTwo.delete(previewId);

        // Coordinator 1 must observe the deletion.
        assertThrows(
                IOException.class,
                () -> coordinatorOne.load(previewId)
        );
    }


    // =========================================================
    // TEST 4: Remove stale staging files but preserve recent ones.
    // =========================================================

    @Test
    void shouldDeleteOnlyStalePreviewStagingFiles()
            throws Exception {

        Path previewDirectory =
                temporaryDirectory.resolve("staging-cleanup");

        AiImagePreviewStorageService storage =
                new AiImagePreviewStorageService(
                        previewDirectory.toString(),
                        1024 * 1024
                );

        Path staleFile = previewDirectory.resolve("abandoned.part");
        Path recentFile = previewDirectory.resolve("active.part");

        Files.writeString(staleFile, "abandoned");
        Files.writeString(recentFile, "active");

        Files.setLastModifiedTime(
                staleFile,
                FileTime.from(Instant.now().minus(Duration.ofHours(3)))
        );

        Instant cutoff = Instant.now().minus(Duration.ofHours(2));

        int deletedCount =
                storage.deleteStaleStagingFiles(cutoff);

        assertEquals(1, deletedCount);

        assertFalse(Files.exists(staleFile));
        assertTrue(Files.exists(recentFile));
    }


    // =========================================================
    // TEST 5: Identify stale published PNG files safely.
    // =========================================================

    @Test
    void shouldIdentifyOnlyOldUuidNamedPublishedPreviews()
            throws Exception {

        Path previewDirectory =
                temporaryDirectory.resolve("orphan-preview-scan");

        AiImagePreviewStorageService storage =
                new AiImagePreviewStorageService(
                        previewDirectory.toString(),
                        1024 * 1024
                );

        UUID stalePreviewId = UUID.randomUUID();
        UUID recentPreviewId = UUID.randomUUID();

        Path stalePreview =
                previewDirectory.resolve(stalePreviewId + ".png");

        Path recentPreview =
                previewDirectory.resolve(recentPreviewId + ".png");

        Path invalidFilename =
                previewDirectory.resolve("unrelated.png");

        Files.writeString(stalePreview, "old preview");
        Files.writeString(recentPreview, "recent preview");
        Files.writeString(invalidFilename, "unrelated file");

        Files.setLastModifiedTime(
                stalePreview,
                FileTime.from(Instant.now().minus(Duration.ofHours(3)))
        );

        Instant cutoff = Instant.now().minus(Duration.ofHours(2));

        List<UUID> candidates =
                storage.findStalePublishedPreviewIds(cutoff);

        assertEquals(
                List.of(stalePreviewId),
                candidates
        );

        // Identification must not itself delete files.
        assertTrue(Files.exists(stalePreview));
        assertTrue(Files.exists(recentPreview));
        assertTrue(Files.exists(invalidFilename));
    }
}