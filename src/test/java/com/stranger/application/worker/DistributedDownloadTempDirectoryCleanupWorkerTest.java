package com.stranger.application.worker;

import com.stranger.application.storage.TemporaryDirectoryLease;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class DistributedDownloadTempDirectoryCleanupWorkerTest {

    @TempDir
    Path temporaryRoot;

    @Test
    void shouldDeleteStaleAbandonedDownloadDirectory()
            throws IOException {

        Path directory = createDownloadDirectory();

        Path file = directory.resolve("object.bin");

        Files.writeString(file, "abandoned download");

        makeDirectoryStale(directory);

        DistributedDownloadTempDirectoryCleanupWorker worker =
                new DistributedDownloadTempDirectoryCleanupWorker(
                        temporaryRoot,
                        60_000
                );

        worker.cleanupStaleDirectories();

        assertFalse(Files.exists(directory));
        assertFalse(Files.exists(getLeaseFile(directory)));
    }

    @Test
    void shouldPreserveActiveDownloadDirectory()
            throws IOException {

        Path directory = createDownloadDirectory();

        Files.writeString(
                directory.resolve("object.bin"),
                "active download"
        );

        TemporaryDirectoryLease lease =
                TemporaryDirectoryLease.acquire(directory);

        try {

            makeDirectoryStale(directory);

            DistributedDownloadTempDirectoryCleanupWorker worker =
                    new DistributedDownloadTempDirectoryCleanupWorker(
                            temporaryRoot,
                            60_000
                    );

            worker.cleanupStaleDirectories();

            assertTrue(
                    Files.exists(directory),
                    "An active download must not be deleted."
            );

            assertTrue(
                    Files.exists(directory.resolve("object.bin"))
            );

        } finally {
            lease.close();
        }
    }

    @Test
    void shouldDeletePreviouslyActiveDirectoryAfterLeaseIsReleased()
            throws IOException {

        Path directory = createDownloadDirectory();

        Files.writeString(
                directory.resolve("object.bin"),
                "completed download"
        );

        TemporaryDirectoryLease lease =
                TemporaryDirectoryLease.acquire(directory);

        makeDirectoryStale(directory);

        lease.close();

        DistributedDownloadTempDirectoryCleanupWorker worker =
                new DistributedDownloadTempDirectoryCleanupWorker(
                        temporaryRoot,
                        60_000
                );

        worker.cleanupStaleDirectories();

        assertFalse(Files.exists(directory));
    }

    @Test
    void shouldPreserveRecentDownloadDirectory()
            throws IOException {

        Path directory = createDownloadDirectory();

        Files.writeString(
                directory.resolve("object.bin"),
                "recent download"
        );

        DistributedDownloadTempDirectoryCleanupWorker worker =
                new DistributedDownloadTempDirectoryCleanupWorker(
                        temporaryRoot,
                        60_000
                );

        worker.cleanupStaleDirectories();

        assertTrue(Files.exists(directory));
    }

    private Path createDownloadDirectory() throws IOException {

        return Files.createTempDirectory(
                temporaryRoot,
                "storapp-download-"
        );
    }

    private void makeDirectoryStale(Path directory)
            throws IOException {

        Files.setLastModifiedTime(
                directory,
                FileTime.from(
                        Instant.now().minusSeconds(120)
                )
        );
    }

    private Path getLeaseFile(Path directory) {

        return directory.resolveSibling(
                directory.getFileName() + ".lease"
        );
    }
}