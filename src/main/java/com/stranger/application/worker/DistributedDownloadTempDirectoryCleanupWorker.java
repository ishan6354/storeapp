package com.stranger.application.worker;

import com.stranger.application.storage.TemporaryDirectoryCleanup;
import com.stranger.application.storage.TemporaryDirectoryLease;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Optional;

/**
 * Removes abandoned distributed-download temporary directories.
 *
 * Active directories are protected by filesystem leases, including
 * downloads being served by another coordinator on the same filesystem.
 */
@Component
public class DistributedDownloadTempDirectoryCleanupWorker {

    private static final Logger log =
            LoggerFactory.getLogger(
                    DistributedDownloadTempDirectoryCleanupWorker.class
            );

    private static final String DIRECTORY_PATTERN =
            "storapp-download-*";

    private final Path temporaryRoot;

    private final long retentionMs;

    @Autowired
    public DistributedDownloadTempDirectoryCleanupWorker(
            @Value("${storeapp.download.temp-retention-ms:86400000}")
            long retentionMs
    ) {

        this(
                Path.of(System.getProperty("java.io.tmpdir")),
                retentionMs
        );
    }

    public DistributedDownloadTempDirectoryCleanupWorker(
            Path temporaryRoot,
            long retentionMs
    ) {

        if (retentionMs < 0) {
            throw new IllegalArgumentException(
                    "Download temporary-directory retention cannot be negative."
            );
        }

        this.temporaryRoot = temporaryRoot.toAbsolutePath().normalize();
        this.retentionMs = retentionMs;
    }

    @Scheduled(
            fixedDelayString =
                    "${storeapp.download.temp-cleanup-interval-ms:600000}"
    )
    public void cleanupStaleDirectories() {

        if (!Files.isDirectory(temporaryRoot)) {
            return;
        }

        Instant cutoff = Instant.now().minusMillis(retentionMs);

        try (DirectoryStream<Path> directories =
                     Files.newDirectoryStream(
                             temporaryRoot,
                             DIRECTORY_PATTERN
                     )) {

            for (Path directory : directories) {
                cleanupIfStale(directory, cutoff);
            }

        } catch (IOException | RuntimeException exception) {

            log.error(
                    "Failed to scan distributed-download temporary directories in {}",
                    temporaryRoot,
                    exception
            );
        }
    }

    private void cleanupIfStale(
            Path directory,
            Instant cutoff
    ) {

        try {

            if (!isStaleDirectory(directory, cutoff)) {
                return;
            }

            Optional<TemporaryDirectoryLease> leaseResult =
                    TemporaryDirectoryLease.tryAcquire(directory);

            if (leaseResult.isEmpty()) {
                return;
            }

            try (TemporaryDirectoryLease ignored = leaseResult.get()) {

                // Recheck after acquiring the lease.
                if (!isStaleDirectory(directory, cutoff)) {
                    return;
                }

                TemporaryDirectoryCleanup.deleteRecursively(directory);

                log.info(
                        "Removed stale distributed-download directory: {}",
                        directory
                );
            }

        } catch (IOException | RuntimeException exception) {

            // A failure for one directory must not stop the remaining cleanup.
            log.warn(
                    "Could not clean stale distributed-download directory: {}",
                    directory,
                    exception
            );
        }
    }

    private boolean isStaleDirectory(
            Path directory,
            Instant cutoff
    ) throws IOException {

        if (!Files.isDirectory(
                directory,
                LinkOption.NOFOLLOW_LINKS
        )) {
            return false;
        }

        FileTime lastModified = Files.getLastModifiedTime(
                directory,
                LinkOption.NOFOLLOW_LINKS
        );

        return lastModified.toInstant().isBefore(cutoff);
    }
}