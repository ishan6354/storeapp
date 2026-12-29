package com.stranger.application.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Prevents stale-directory cleanup from deleting an active download.
 *
 * The lease file is stored beside the temporary directory so that
 * the directory can be deleted while the lease remains held.
 */
public final class TemporaryDirectoryLease implements AutoCloseable {

    private final Path leaseFile;
    private final FileChannel channel;
    private final FileLock lock;

    private final AtomicBoolean closed = new AtomicBoolean();

    private TemporaryDirectoryLease(
            Path leaseFile,
            FileChannel channel,
            FileLock lock
    ) {

        this.leaseFile = leaseFile;
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Acquires an exclusive lease for a newly created download directory.
     */
    public static TemporaryDirectoryLease acquire(
            Path temporaryDirectory
    ) throws IOException {

        Path leaseFile = getLeaseFile(temporaryDirectory);

        FileChannel channel = FileChannel.open(
                leaseFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
        );

        try {

            FileLock lock = channel.lock();

            return new TemporaryDirectoryLease(
                    leaseFile,
                    channel,
                    lock
            );

        } catch (IOException | RuntimeException exception) {

            closeAfterFailure(channel, exception);

            throw exception;
        }
    }

    /**
     * Attempts to acquire a lease without waiting.
     *
     * An empty result means another coordinator or request
     * currently owns the directory.
     */
    public static Optional<TemporaryDirectoryLease> tryAcquire(
            Path temporaryDirectory
    ) throws IOException {

        Path leaseFile = getLeaseFile(temporaryDirectory);

        FileChannel channel = FileChannel.open(
                leaseFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
        );

        try {

            FileLock lock;

            try {
                lock = channel.tryLock();

            } catch (OverlappingFileLockException exception) {

                channel.close();

                return Optional.empty();
            }

            if (lock == null) {

                channel.close();

                return Optional.empty();
            }

            return Optional.of(
                    new TemporaryDirectoryLease(
                            leaseFile,
                            channel,
                            lock
                    )
            );

        } catch (IOException | RuntimeException exception) {

            closeAfterFailure(channel, exception);

            throw exception;
        }
    }

    private static Path getLeaseFile(Path temporaryDirectory) {

        Path directoryName = temporaryDirectory.getFileName();

        if (directoryName == null) {
            throw new IllegalArgumentException(
                    "Temporary directory must have a directory name."
            );
        }

        return temporaryDirectory.resolveSibling(
                directoryName + ".lease"
        );
    }

    private static void closeAfterFailure(
            FileChannel channel,
            Throwable originalFailure
    ) {

        try {
            channel.close();

        } catch (IOException cleanupException) {

            originalFailure.addSuppressed(cleanupException);
        }
    }

    /**
     * Releases the lease and removes its sibling lock file.
     *
     * The caller must delete the temporary directory before
     * releasing the lease.
     */
    @Override
    public void close() throws IOException {

        if (!closed.compareAndSet(false, true)) {
            return;
        }

        IOException failure = null;

        try {
            lock.release();

        } catch (IOException exception) {
            failure = exception;
        }

        try {
            channel.close();

        } catch (IOException exception) {

            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        }

        try {
            Files.deleteIfExists(leaseFile);

        } catch (IOException exception) {

            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        }

        if (failure != null) {
            throw failure;
        }
    }
}