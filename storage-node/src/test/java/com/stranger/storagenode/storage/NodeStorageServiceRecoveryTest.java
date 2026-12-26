package com.stranger.storagenode.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NodeStorageServiceRecoveryTest {

    @TempDir
    Path storageRoot;

    @Test
    void removesTemporaryFilesAndPreservesPermanentData() throws IOException {

        // Create the storage service using an isolated temporary directory.
        NodeStorageService storageService =
                new NodeStorageService(storageRoot.toString());

        UUID objectId = UUID.randomUUID();

        // Create a directory representing a stored object.
        Path objectDirectory = Files.createDirectories(
                storageRoot.resolve(objectId.toString())
        );

        // Simulate temporary files left behind by interrupted uploads.
        Path temporaryChunk1 = Files.createFile(
                objectDirectory.resolve(".chunk-1-test.tmp")
        );

        Path temporaryChunk2 = Files.createFile(
                objectDirectory.resolve(".chunk-2-test.tmp")
        );

        // Create a permanent chunk that recovery must preserve.
        Path permanentChunk = Files.createFile(
                objectDirectory.resolve("chunk-1.bin")
        );

        // Create an unrelated temporary file that must also be preserved.
        Path unrelatedTemporaryFile = Files.createFile(
                objectDirectory.resolve(".other-file.tmp")
        );

        // Create a deletion tombstone that must never be removed by this cleanup.
        Path tombstoneDirectory = Files.createDirectories(
                storageRoot.resolve(".tombstones")
        );

        Path tombstone = Files.createFile(
                tombstoneDirectory.resolve(objectId + ".deleted")
        );

        // Execute startup recovery.
        int removedFiles = storageService.recoverTemporaryFiles();

        // Exactly the two abandoned chunk files should be removed.
        assertEquals(2, removedFiles);

        assertFalse(Files.exists(temporaryChunk1));
        assertFalse(Files.exists(temporaryChunk2));

        // Permanent data and unrelated files must remain untouched.
        assertTrue(Files.exists(permanentChunk));
        assertTrue(Files.exists(unrelatedTemporaryFile));
        assertTrue(Files.exists(tombstone));
    }

    @Test
    void returnsZeroWhenNoTemporaryFilesExist() throws IOException {

        // Create a fresh storage service with an empty storage directory.
        NodeStorageService storageService =
                new NodeStorageService(storageRoot.toString());

        // Recovery should complete without deleting anything.
        int removedFiles = storageService.recoverTemporaryFiles();

        assertEquals(0, removedFiles);
    }
}