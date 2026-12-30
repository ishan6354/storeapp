package com.stranger.storagenode.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class StorageDiskHealthIndicatorTest {

    @TempDir
    Path storageRoot;

    @Test
    void reportsUpWhenStorageIsWritableAndSpaceIsSufficient()
            throws IOException {

        // Create storage using an isolated temporary directory.
        NodeStorageService storageService =
                new NodeStorageService(storageRoot.toString());

        // A zero-byte minimum means available disk space is sufficient.
        StorageDiskHealthIndicator indicator =
                new StorageDiskHealthIndicator(storageService, 0);

        Health health = indicator.health();

        assertEquals(Status.UP, health.getStatus());
        assertEquals(true, health.getDetails().get("writable"));
        assertEquals(true, health.getDetails().get("sufficientSpace"));
    }

    @Test
    void reportsDownWhenMinimumFreeSpaceCannotBeMet()
            throws IOException {

        NodeStorageService storageService =
                new NodeStorageService(storageRoot.toString());

        // No normal filesystem can provide Long.MAX_VALUE bytes of free space.
        StorageDiskHealthIndicator indicator =
                new StorageDiskHealthIndicator(
                        storageService,
                        Long.MAX_VALUE
                );

        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());

        // The filesystem should still be writable.
        assertEquals(true, health.getDetails().get("writable"));

        // But it cannot satisfy the required free-space threshold.
        assertEquals(false, health.getDetails().get("sufficientSpace"));
    }
}