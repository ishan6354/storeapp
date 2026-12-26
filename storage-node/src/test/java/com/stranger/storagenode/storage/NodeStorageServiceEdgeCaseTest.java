package com.stranger.storagenode.storage;

import com.stranger.storagenode.exception.ChunkConflictException;
import com.stranger.storagenode.exception.ChunkNotFoundException;
import com.stranger.storagenode.exception.InvalidChunkException;
import com.stranger.storagenode.exception.ObjectDeletedException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;


/**
 * Tests edge cases in NodeStorageService.
 *
 * These tests focus on physical chunk-storage correctness,
 * particularly retries, conflicting writes, deletion and concurrency.
 *
 * Every test uses an isolated temporary directory so that
 * no real storage data can be modified.
 */
class NodeStorageServiceEdgeCaseTest {

    @TempDir
    Path storageRoot;

    private NodeStorageService storageService;

    private UUID objectId;


    @BeforeEach
    void setUp() throws IOException {

        // Initialize storage using an isolated temporary directory.
        storageService = new NodeStorageService(
                storageRoot.toString()
        );

        objectId = UUID.randomUUID();
    }


    // ============================================================
    // 1. IDENTICAL CHUNK RETRY
    // ============================================================

    @Test
    void shouldAcceptIdenticalChunkUploadRetry() throws IOException {

        byte[] chunkContents =
                "This is a sample distributed storage chunk."
                        .getBytes();

        // Store the chunk for the first time.
        StoredChunk firstUpload = storageService.store(
                objectId,
                1,
                new ByteArrayInputStream(chunkContents)
        );

        // Retry the exact same upload.
        StoredChunk secondUpload = storageService.store(
                objectId,
                1,
                new ByteArrayInputStream(chunkContents)
        );

        // Both operations should report identical metadata.
        assertEquals(
                firstUpload.sizeBytes(),
                secondUpload.sizeBytes()
        );

        assertEquals(
                firstUpload.checksumSha256(),
                secondUpload.checksumSha256()
        );

        // The physical chunk must contain the original data.
        assertArrayEquals(
                chunkContents,
                readStoredChunk()
        );

        // No abandoned temporary files should remain.
        assertNoTemporaryChunkFiles();
    }


    // ============================================================
    // 2. CONFLICTING CHUNK UPLOAD
    // ============================================================

    @Test
    void shouldRejectDifferentContentsForExistingChunk()
            throws IOException {

        byte[] originalContents =
                "Original chunk contents".getBytes();

        byte[] conflictingContents =
                "Different chunk contents".getBytes();

        // Store the original chunk.
        storageService.store(
                objectId,
                1,
                new ByteArrayInputStream(originalContents)
        );

        // Attempt to overwrite it with different data.
        assertThrows(
                ChunkConflictException.class,
                () -> storageService.store(
                        objectId,
                        1,
                        new ByteArrayInputStream(conflictingContents)
                )
        );

        // The original chunk must remain unchanged.
        assertArrayEquals(
                originalContents,
                readStoredChunk()
        );

        assertNoTemporaryChunkFiles();
    }


    // ============================================================
    // 3. EMPTY CHUNK UPLOAD
    // ============================================================

    @Test
    void shouldRejectEmptyChunkUpload() throws IOException {

        /*
         * The storage controller already rejects empty multipart files.
         *
         * The storage service should enforce this invariant independently
         * so that other callers cannot store empty chunks.
         */
        assertThrows(
                InvalidChunkException.class,
                () -> storageService.store(
                        objectId,
                        1,
                        new ByteArrayInputStream(new byte[0])
                )
        );

        // An empty chunk must not become permanent storage data.
        assertFalse(Files.exists(getStoredChunkPath()));

        // Its temporary file must also be removed.
        assertNoTemporaryChunkFiles();
    }


    // ============================================================
    // 4. UPLOAD AFTER OBJECT DELETION
    // ============================================================

    @Test
    void shouldRejectUploadAfterObjectDeletion()
            throws IOException {

        // Create the permanent deletion tombstone.
        storageService.deleteObject(objectId);

        // Attempt to recreate the deleted object by uploading a chunk.
        assertThrows(
                ObjectDeletedException.class,
                () -> storageService.store(
                        objectId,
                        1,
                        new ByteArrayInputStream(
                                "New chunk".getBytes()
                        )
                )
        );

        // No object directory should have been recreated.
        assertFalse(
                Files.exists(storageRoot.resolve(objectId.toString()))
        );
    }


    // ============================================================
    // 5. REPEATED OBJECT DELETION
    // ============================================================

    @Test
    void shouldAllowRepeatedObjectDeletion() throws IOException {

        // First store a physical chunk.
        storageService.store(
                objectId,
                1,
                new ByteArrayInputStream(
                        "Stored contents".getBytes()
                )
        );

        // Delete the object.
        assertDoesNotThrow(
                () -> storageService.deleteObject(objectId)
        );

        // Deleting the same object again should remain successful.
        assertDoesNotThrow(
                () -> storageService.deleteObject(objectId)
        );

        // The physical object directory must remain deleted.
        assertFalse(
                Files.exists(storageRoot.resolve(objectId.toString()))
        );

        // The permanent tombstone must still exist.
        assertTrue(
                Files.exists(
                        storageRoot.resolve(".tombstones")
                                .resolve(objectId + ".deleted")
                )
        );
    }


    // ============================================================
    // 6. LOADING A MISSING CHUNK
    // ============================================================

    @Test
    void shouldRejectLoadingMissingChunk() {

        assertThrows(
                ChunkNotFoundException.class,
                () -> storageService.load(objectId, 1)
        );
    }


    // ============================================================
    // 7. REPEATED CHUNK DELETION
    // ============================================================

    @Test
    void shouldAllowRepeatedDeletionOfMissingChunk()
            throws IOException {

        // Create and store a chunk.
        storageService.store(
                objectId,
                1,
                new ByteArrayInputStream(
                        "Chunk data".getBytes()
                )
        );

        // Delete the chunk.
        assertDoesNotThrow(
                () -> storageService.delete(objectId, 1)
        );

        // Deleting the same chunk again must not fail.
        assertDoesNotThrow(
                () -> storageService.delete(objectId, 1)
        );

        // Loading the deleted chunk must fail.
        assertThrows(
                ChunkNotFoundException.class,
                () -> storageService.load(objectId, 1)
        );
    }


    // ============================================================
    // 8. CONCURRENT IDENTICAL UPLOADS
    // ============================================================

    @Test
    void shouldHandleConcurrentIdenticalUploads()
            throws Exception {

        byte[] contents =
                "Identical concurrent chunk contents".getBytes();

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch ready = new CountDownLatch(2);

        CountDownLatch start = new CountDownLatch(1);

        try {

            // Both requests wait until the test releases them together.
            Callable<StoredChunk> upload = () -> {

                ready.countDown();

                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(
                            "Concurrent upload did not start."
                    );
                }

                return storageService.store(
                        objectId,
                        1,
                        new ByteArrayInputStream(contents)
                );
            };

            Future<StoredChunk> firstUpload =
                    executor.submit(upload);

            Future<StoredChunk> secondUpload =
                    executor.submit(upload);


            // Ensure both threads are ready before starting.
            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "Both upload threads must be ready."
            );

            // Release both requests.
            start.countDown();


            StoredChunk first = firstUpload.get(
                    10,
                    TimeUnit.SECONDS
            );

            StoredChunk second = secondUpload.get(
                    10,
                    TimeUnit.SECONDS
            );


            // Both concurrent uploads must succeed.
            assertEquals(first.sizeBytes(), second.sizeBytes());

            assertEquals(
                    first.checksumSha256(),
                    second.checksumSha256()
            );

            // The resulting physical data must be correct.
            assertArrayEquals(contents, readStoredChunk());

            assertNoTemporaryChunkFiles();

        } finally {

            // Always terminate the test threads.
            executor.shutdownNow();
        }
    }


    // ============================================================
    // 9. CONCURRENT CONFLICTING UPLOADS
    // ============================================================

    @Test
    void shouldAllowOnlyOneOfTwoConflictingUploads()
            throws Exception {

        byte[] firstContents =
                "First upload contents".getBytes();

        byte[] secondContents =
                "Second upload contents".getBytes();

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch ready = new CountDownLatch(2);

        CountDownLatch start = new CountDownLatch(1);

        try {

            // Each upload reports true if it wins and false if it conflicts.
            Callable<Boolean> firstUpload = createConflictingUpload(
                    firstContents,
                    ready,
                    start
            );

            Callable<Boolean> secondUpload = createConflictingUpload(
                    secondContents,
                    ready,
                    start
            );


            Future<Boolean> firstResult =
                    executor.submit(firstUpload);

            Future<Boolean> secondResult =
                    executor.submit(secondUpload);


            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "Both upload threads must be ready."
            );

            // Start both requests at approximately the same time.
            start.countDown();


            boolean firstSucceeded = firstResult.get(
                    10,
                    TimeUnit.SECONDS
            );

            boolean secondSucceeded = secondResult.get(
                    10,
                    TimeUnit.SECONDS
            );


            /*
             * Exactly one request must succeed.
             *
             * The other request must receive ChunkConflictException.
             */
            assertNotEquals(firstSucceeded, secondSucceeded);


            // Only one of the two complete payloads may be stored.
            byte[] actualContents = readStoredChunk();

            assertTrue(
                    java.util.Arrays.equals(firstContents, actualContents)
                            || java.util.Arrays.equals(
                            secondContents,
                            actualContents
                    ),
                    "Stored chunk must match one complete upload."
            );

            // No partial temporary data should remain.
            assertNoTemporaryChunkFiles();

        } finally {

            executor.shutdownNow();
        }
    }

    // ============================================================
// 10. CONCURRENT UPLOAD AND OBJECT DELETION
// ============================================================

    @Test
    void shouldPreventConcurrentUploadFromRecreatingDeletedObject()
            throws Exception {

        byte[] contents =
                "Upload that must finish before object deletion".getBytes();

        // Signals that the upload has reached its InputStream read.
        // At this point, store() has already acquired the object write lock.
        CountDownLatch uploadReading = new CountDownLatch(1);

        // Allows the upload to continue after deletion has started waiting.
        CountDownLatch allowUploadToFinish = new CountDownLatch(1);

        // Signals that the deletion thread is about to request the object lock.
        CountDownLatch deletionStarted = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        /*
         * Pause the upload while it holds the object's exclusive lock.
         *
         * ByteArrayInputStream lets us control exactly when the upload
         * receives its data without introducing network dependencies.
         */
        ByteArrayInputStream blockingInput =
                new ByteArrayInputStream(contents) {

                    private boolean pauseApplied;

                    @Override
                    public synchronized int read(
                            byte[] buffer,
                            int offset,
                            int length
                    ) {

                        // Pause only the first read.
                        if (!pauseApplied) {

                            pauseApplied = true;

                            uploadReading.countDown();

                            try {

                                if (!allowUploadToFinish.await(
                                        5,
                                        TimeUnit.SECONDS
                                )) {

                                    throw new IOException(
                                            "Timed out waiting to release the upload."
                                    );
                                }

                            } catch (InterruptedException | IOException exception) {

                                Thread.currentThread().interrupt();

                                try {
                                    throw new IOException(
                                            "Upload was interrupted.",
                                            exception
                                    );
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            }
                        }

                        return super.read(buffer, offset, length);
                    }
                };

        try {

            // Start the upload on a separate thread.
            Future<StoredChunk> uploadFuture = executor.submit(
                    () -> storageService.store(
                            objectId,
                            1,
                            blockingInput
                    )
            );

            /*
             * Wait until store() reaches the InputStream.
             *
             * The production implementation acquires the object write lock
             * before reading this stream.
             */
            assertTrue(
                    uploadReading.await(5, TimeUnit.SECONDS),
                    "Upload must reach its InputStream."
            );

            // Start object-wide deletion on another thread.
            Future<Void> deletionFuture = executor.submit(() -> {

                deletionStarted.countDown();

                storageService.deleteObject(objectId);

                return null;
            });

            assertTrue(
                    deletionStarted.await(5, TimeUnit.SECONDS),
                    "Deletion thread must start."
            );

            /*
             * Deletion must remain blocked while the upload owns the lock.
             *
             * The bounded wait verifies that deletion cannot complete
             * while the upload is still inside its protected operation.
             */
            assertThrows(
                    TimeoutException.class,
                    () -> deletionFuture.get(200, TimeUnit.MILLISECONDS),
                    "Object deletion must wait for the active upload."
            );

            // Allow the upload to finish and release its object lock.
            allowUploadToFinish.countDown();

            // The upload must finish successfully.
            StoredChunk uploadedChunk = uploadFuture.get(
                    5,
                    TimeUnit.SECONDS
            );

            assertEquals(
                    contents.length,
                    uploadedChunk.sizeBytes()
            );

            // Deletion should now acquire the lock and finish successfully.
            deletionFuture.get(
                    5,
                    TimeUnit.SECONDS
            );

            // The physical object directory must be gone.
            assertFalse(
                    Files.exists(storageRoot.resolve(objectId.toString()))
            );

            // The permanent tombstone must remain.
            Path tombstone = storageRoot
                    .resolve(".tombstones")
                    .resolve(objectId + ".deleted");

            assertTrue(
                    Files.exists(tombstone),
                    "Deletion must leave a permanent tombstone."
            );

            // A subsequent upload must not recreate the deleted object.
            assertThrows(
                    ObjectDeletedException.class,
                    () -> storageService.store(
                            objectId,
                            1,
                            new ByteArrayInputStream(contents)
                    )
            );

            // No temporary upload files should remain.
            assertNoTemporaryChunkFiles();

        } finally {

            // Prevent a blocked upload from hanging the test during failure.
            allowUploadToFinish.countDown();

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Concurrency test threads must terminate."
            );
        }
    }


    // ============================================================
    // HELPER METHODS
    // ============================================================

    /**
     * Creates a concurrent upload task for the conflict test.
     *
     * @return true if the upload succeeds, false if it conflicts
     */
    private Callable<Boolean> createConflictingUpload(
            byte[] contents,
            CountDownLatch ready,
            CountDownLatch start
    ) {

        return () -> {

            ready.countDown();

            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "Concurrent upload did not start."
                );
            }

            try {

                storageService.store(
                        objectId,
                        1,
                        new ByteArrayInputStream(contents)
                );

                return true;

            } catch (ChunkConflictException exception) {

                // A conflicting upload is an expected test outcome.
                return false;
            }
        };
    }


    // Read the physical chunk from the isolated test directory.
    private byte[] readStoredChunk() throws IOException {

        return Files.readAllBytes(getStoredChunkPath());
    }


    // Construct the expected path of the first stored chunk.
    private Path getStoredChunkPath() {

        return storageRoot
                .resolve(objectId.toString())
                .resolve("chunk-1.bin");
    }


    /**
     * Verify that failed and successful uploads do not leave
     * abandoned temporary chunk files.
     */
    private void assertNoTemporaryChunkFiles()
            throws IOException {

        Path objectDirectory =
                storageRoot.resolve(objectId.toString());

        if (!Files.exists(objectDirectory)) {
            return;
        }

        try (Stream<Path> paths = Files.list(objectDirectory)) {

            boolean temporaryFileExists = paths.anyMatch(path -> {

                String filename =
                        path.getFileName().toString();

                return filename.startsWith(".chunk-")
                        && filename.endsWith(".tmp");
            });

            assertFalse(
                    temporaryFileExists,
                    "Temporary chunk files should have been cleaned up."
            );
        }
    }
}