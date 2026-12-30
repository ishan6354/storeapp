package com.stranger.storagenode.storage;

import com.stranger.storagenode.exception.ChunkConflictException;
import com.stranger.storagenode.exception.ChunkNotFoundException;
import com.stranger.storagenode.exception.InvalidChunkException;
import com.stranger.storagenode.exception.ObjectDeletedException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.StampedLock;



@Service
public class NodeStorageService {

    private final Path rootDirectory;

    // Stores permanent deletion markers outside individual object directories.
    private final Path tombstoneDirectory;

    // A fixed number of locks prevents an unlimited number of lock objects.
    private static final int LOCK_STRIPES = 256;

    // StampedLock supports concurrent readers and exclusive writers.
    // Its stamps can be released by a different thread.
    private final StampedLock[] objectLocks = createObjectLocks();


    public NodeStorageService(
            @Value("${storeapp.storage.root}") String storageRoot
    ) throws IOException {

        // Resolve the configured storage directory.
        this.rootDirectory = Path.of(storageRoot)
                .toAbsolutePath()
                .normalize();

        // Create the storage root before creating the tombstone directory.
        Files.createDirectories(rootDirectory);

        // Create the directory where permanent deletion markers are stored.
        this.tombstoneDirectory = rootDirectory
                .resolve(".tombstones")
                .normalize();

        // Ensure the tombstone directory remains inside the storage root.
        if (!tombstoneDirectory.startsWith(rootDirectory)
                || tombstoneDirectory.equals(rootDirectory)) {

            throw new IllegalStateException(
                    "Invalid tombstone directory."
            );
        }

        Files.createDirectories(tombstoneDirectory);
    }

    public StoredChunk store(
            UUID objectId,
            int chunkNumber,
            InputStream input
    ) throws IOException {

        // Take ownership of the incoming stream immediately.
        // This guarantees that it is closed even if validation fails.
        try (InputStream source = input) {

            // Acquire exclusive access for this object's storage operation.
            StampedLock lock = lockFor(objectId);
            long stamp = lock.writeLock();

            try {

                // Reject writes for objects that have already been deleted.
                ensureObjectNotDeleted(objectId);

                validateChunkNumber(chunkNumber);

                // Resolve the directory belonging to this object.
                Path objectDirectory = rootDirectory
                        .resolve(objectId.toString())
                        .normalize();

                // Ensure the object directory cannot escape the storage root.
                if (!objectDirectory.startsWith(rootDirectory)
                        || objectDirectory.equals(rootDirectory)) {

                    throw new IllegalArgumentException(
                            "Invalid object storage directory."
                    );
                }

                Files.createDirectories(objectDirectory);

                // Resolve the permanent chunk location.
                Path chunkPath = getChunkPath(objectId, chunkNumber);

                Path temporaryPath = null;

                // Track the original failure so cleanup cannot hide it.
                Throwable operationFailure = null;

                try {

                    // Write incoming bytes to a temporary file first.
                    temporaryPath = Files.createTempFile(
                            objectDirectory,
                            ".chunk-" + chunkNumber + "-",
                            ".tmp"
                    );

                    MessageDigest digest = createSha256Digest();

                    long sizeBytes = 0;

                    try (OutputStream output = Files.newOutputStream(
                            temporaryPath,
                            StandardOpenOption.WRITE,
                            StandardOpenOption.TRUNCATE_EXISTING
                    )) {

                        // Calculate the checksum while streaming incoming bytes.
                        DigestInputStream digestInput =
                                new DigestInputStream(source, digest);

                        byte[] buffer = new byte[8192];

                        int bytesRead;

                        while ((bytesRead = digestInput.read(buffer)) != -1) {

                            output.write(buffer, 0, bytesRead);

                            sizeBytes += bytesRead;
                        }
                    }

                    /*
                     * Reject empty chunks at the storage-service level.
                     *
                     * The controller already validates multipart uploads,
                     * but other internal callers could invoke this service
                     * directly.
                     *
                     * Throwing here also triggers the existing finally block,
                     * which removes the temporary file.
                     */
                    if (sizeBytes == 0) {

                        throw new InvalidChunkException(
                                "Chunk cannot be empty."
                        );
                    }

                    StoredChunk incomingChunk = new StoredChunk(
                            sizeBytes,
                            HexFormat.of().formatHex(digest.digest())
                    );

                    // Check the tombstone again before committing the chunk.
                    ensureObjectNotDeleted(objectId);

                    try {

                        // Never overwrite an existing physical chunk.
                        Files.move(temporaryPath, chunkPath);

                        return incomingChunk;

                    } catch (FileAlreadyExistsException exception) {

                        // An identical retry is treated as a successful operation.
                        StoredChunk existingChunk = calculateMetadata(chunkPath);

                        boolean sameSize =
                                incomingChunk.sizeBytes()
                                        == existingChunk.sizeBytes();

                        boolean sameChecksum =
                                incomingChunk.checksumSha256().equals(
                                        existingChunk.checksumSha256()
                                );

                        if (sameSize && sameChecksum) {
                            return existingChunk;
                        }

                        throw new ChunkConflictException(
                                "A chunk with different contents already exists."
                        );
                    }

                } catch (IOException | RuntimeException | Error exception) {

                    // Remember the original failure before rethrowing it.
                    operationFailure = exception;

                    throw exception;

                } finally {

                    // Always attempt to remove temporary data.
                    if (temporaryPath != null) {

                        try {

                            Files.deleteIfExists(temporaryPath);

                        } catch (IOException cleanupException) {

                            if (operationFailure != null) {

                                // Preserve the original failure.
                                operationFailure.addSuppressed(cleanupException);

                            } else {

                                // Report cleanup failure if storage otherwise succeeded.
                                throw cleanupException;
                            }
                        }
                    }
                }

            } finally {

                // Always release exclusive access.
                lock.unlockWrite(stamp);
            }
        }
    }

    /**
     * Removes temporary chunk files left behind by interrupted uploads.
     *
     * This runs during startup, before the storage node is considered ready.
     * Permanent chunk files and deletion tombstones are left untouched.
     */
    public int recoverTemporaryFiles() throws IOException {

        int removedFiles = 0;

        // Walk through the storage directory and its object subdirectories.
        try (var paths = Files.walk(rootDirectory)) {

            // Find only regular files matching our chunk temporary-file naming convention.
            for (Path path : paths
                    .filter(candidate -> Files.isRegularFile(
                            candidate,
                            LinkOption.NOFOLLOW_LINKS
                    ))
                    .filter(candidate -> {
                        String filename = candidate.getFileName().toString();

                        return filename.startsWith(".chunk-")
                                && filename.endsWith(".tmp");
                    })
                    .toList()) {

                // Remove the incomplete file left by an interrupted upload.
                if (Files.deleteIfExists(path)) {
                    removedFiles++;
                }
            }
        }

        return removedFiles;
    }


    public StorageReadiness checkReadiness(long minimumFreeSpaceBytes) {

        long usableSpaceBytes = 0;

        Path probeFile = null;

        try {

            // Verify that the configured storage directory exists.
            if (!Files.isDirectory(rootDirectory)) {

                return new StorageReadiness(
                        false,
                        false,
                        0,
                        "Storage directory does not exist."
                );
            }

            // Obtain information about the filesystem containing our root.
            FileStore fileStore = Files.getFileStore(rootDirectory);

            // Calculate remaining usable disk space.
            usableSpaceBytes = fileStore.getUsableSpace();

            // Create a temporary file to verify filesystem write access.
            probeFile = Files.createTempFile(
                    rootDirectory,
                    ".storeapp-health-",
                    ".tmp"
            );

            // Remove the temporary probe file immediately.
            Files.delete(probeFile);

            probeFile = null;

            // Check whether sufficient disk space remains.
            boolean sufficientSpace =
                    usableSpaceBytes >= minimumFreeSpaceBytes;

            if (!sufficientSpace) {

                return new StorageReadiness(
                        true,
                        false,
                        usableSpaceBytes,
                        "Insufficient free disk space."
                );
            }

            return new StorageReadiness(
                    true,
                    true,
                    usableSpaceBytes,
                    "Storage filesystem is ready."
            );

        } catch (IOException exception) {

            // Retry cleaning up a temporary probe file if necessary.
            if (probeFile != null) {

                try {
                    Files.deleteIfExists(probeFile);

                } catch (IOException cleanupException) {
                    exception.addSuppressed(cleanupException);
                }
            }

            return new StorageReadiness(
                    false,
                    false,
                    usableSpaceBytes,
                    "Storage filesystem check failed: "
                            + exception.getMessage()
            );
        }
    }


    public Resource load(
            UUID objectId,
            int chunkNumber
    ) throws IOException {

        validateChunkNumber(chunkNumber);

        Path chunkPath = getChunkPath(objectId, chunkNumber);

        StampedLock lock = lockFor(objectId);

        // Perform an initial check before returning the Resource.
        long stamp = lock.readLock();

        try {

            ensureObjectNotDeleted(objectId);

            if (!Files.isRegularFile(chunkPath)) {
                throw new ChunkNotFoundException(objectId, chunkNumber);
            }

        } finally {

            lock.unlockRead(stamp);
        }

        // Return a Resource that protects the file throughout HTTP streaming.
        return new AbstractResource() {

            @Override
            public String getDescription() {

                return "Chunk " + chunkNumber
                        + " of object " + objectId;
            }


            @Override
            public long contentLength() throws IOException {

                // Acquire a read lock while checking the file size.
                long contentStamp = lock.readLock();

                try {

                    ensureObjectNotDeleted(objectId);

                    if (!Files.isRegularFile(chunkPath)) {
                        throw new ChunkNotFoundException(
                                objectId,
                                chunkNumber
                        );
                    }

                    // Read filesystem metadata instead of opening and
                    // consuming the entire chunk to calculate its length.
                    return Files.size(chunkPath);

                } finally {

                    lock.unlockRead(contentStamp);
                }
            }


            @Override
            public InputStream getInputStream() throws IOException {

                // Acquire a read lock before opening the physical file.
                long streamStamp = lock.readLock();

                boolean lockTransferred = false;

                try {

                    // Recheck the tombstone because deletion might have
                    // started after the initial Resource creation.
                    ensureObjectNotDeleted(objectId);

                    if (!Files.isRegularFile(chunkPath)) {
                        throw new ChunkNotFoundException(
                                objectId,
                                chunkNumber
                        );
                    }

                    // Open the physical chunk while holding the read lock.
                    InputStream input = Files.newInputStream(chunkPath);

                    lockTransferred = true;

                    // Keep the read lock until the HTTP stream is closed.
                    // StampedLock allows the stamp to be released by another thread.
                    return new FilterInputStream(input) {

                        // Prevent accidentally releasing the same lock twice.
                        private final AtomicBoolean closed =
                                new AtomicBoolean(false);

                        @Override
                        public void close() throws IOException {

                            if (!closed.compareAndSet(false, true)) {
                                return;
                            }

                            try {

                                super.close();

                            } finally {

                                // Release the exact read-lock stamp
                                // acquired when the stream was opened.
                                lock.unlockRead(streamStamp);
                            }
                        }
                    };

                } finally {

                    // If opening the stream failed, release the lock here.
                    if (!lockTransferred) {
                        lock.unlockRead(streamStamp);
                    }
                }
            }
        };
    }


    public void delete(
            UUID objectId,
            int chunkNumber
    ) throws IOException {

        // Acquire exclusive access before deleting a physical chunk.
        StampedLock lock = lockFor(objectId);
        long stamp = lock.writeLock();

        try {

            validateChunkNumber(chunkNumber);

            // An object-wide deletion already handles all remaining chunks.
            if (Files.exists(
                    getTombstonePath(objectId),
                    LinkOption.NOFOLLOW_LINKS
            )) {
                return;
            }

            Path chunkPath = getChunkPath(objectId, chunkNumber);

            // Deletion is idempotent.
            Files.deleteIfExists(chunkPath);

        } finally {

            lock.unlockWrite(stamp);
        }
    }


    public void deleteObject(UUID objectId) throws IOException {

        // Acquire exclusive access for the entire object deletion.
        StampedLock lock = lockFor(objectId);
        long stamp = lock.writeLock();

        try {

            // Resolve and validate the object's physical directory.
            Path objectDirectory = rootDirectory
                    .resolve(objectId.toString())
                    .normalize();

            if (!objectDirectory.startsWith(rootDirectory)
                    || objectDirectory.equals(rootDirectory)) {

                throw new IllegalArgumentException(
                        "Invalid object storage directory."
                );
            }

            // Resolve the permanent deletion marker.
            Path tombstonePath = getTombstonePath(objectId);

            // Create the tombstone BEFORE removing physical data.
            // This prevents future writes from recreating the object.
            try {

                Files.createFile(tombstonePath);

            } catch (FileAlreadyExistsException ignored) {

                // An existing tombstone means deletion was previously initiated.
                // Continue deleting any remaining physical files.
            }

            // Deletion is idempotent.
            if (!Files.exists(
                    objectDirectory,
                    LinkOption.NOFOLLOW_LINKS
            )) {
                return;
            }

            // Delete all files and directories belonging to this object.
            // Reverse ordering deletes children before parent directories.
            try (var paths = Files.walk(objectDirectory)) {

                for (Path path : paths
                        .sorted(Comparator.reverseOrder())
                        .toList()) {

                    Files.deleteIfExists(path);
                }
            }

        } finally {

            lock.unlockWrite(stamp);
        }
    }

    private StoredChunk calculateMetadata(Path filePath)
            throws IOException {

        // Create a fresh SHA-256 digest for the existing file.
        MessageDigest digest = createSha256Digest();

        long sizeBytes = 0;

        // DigestInputStream automatically closes the underlying file stream.
        // Reading through it calculates the checksum without loading the
        // entire chunk into memory.
        try (
                DigestInputStream digestInput =
                        new DigestInputStream(
                                Files.newInputStream(filePath),
                                digest
                        )
        ) {

            byte[] buffer = new byte[8192];

            int bytesRead;

            while ((bytesRead = digestInput.read(buffer)) != -1) {
                sizeBytes += bytesRead;
            }
        }

        // Return the actual size and checksum of the existing file.
        return new StoredChunk(
                sizeBytes,
                HexFormat.of().formatHex(digest.digest())
        );
    }


    private Path getChunkPath(UUID objectId, int chunkNumber) {

        // Construct a deterministic path using the object ID and chunk number.
        Path chunkPath = rootDirectory
                .resolve(objectId.toString())
                .resolve("chunk-" + chunkNumber + ".bin")
                .normalize();

        // Ensure the resolved path remains inside our storage directory.
        if (!chunkPath.startsWith(rootDirectory)
                || chunkPath.equals(rootDirectory)) {

            throw new IllegalArgumentException(
                    "Invalid chunk storage path."
            );
        }

        return chunkPath;
    }


    // Reject chunk numbers that are outside the valid range.
    private void validateChunkNumber(int chunkNumber) {

        if (chunkNumber < 1) {
            throw new InvalidChunkException(
                    "Chunk number must be greater than zero."
            );
        }
    }


    private MessageDigest createSha256Digest() {

        try {

            return MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            // SHA-256 is supported by standard Java runtimes.
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }


    // Find the persistent deletion marker for an object.
    private Path getTombstonePath(UUID objectId) {

        Path tombstonePath = tombstoneDirectory
                .resolve(objectId + ".deleted")
                .normalize();

        if (!tombstonePath.startsWith(tombstoneDirectory)
                || tombstonePath.equals(tombstoneDirectory)) {

            throw new IllegalArgumentException(
                    "Invalid tombstone path."
            );
        }

        return tombstonePath;
    }


    // Reject operations that attempt to write to a deleted object.
    private void ensureObjectNotDeleted(UUID objectId) {

        if (Files.exists(
                getTombstonePath(objectId),
                LinkOption.NOFOLLOW_LINKS
        )) {
            throw new ObjectDeletedException(objectId);
        }
    }


    // Return the lock associated with an object.
    // Different objects may occasionally share a lock, which is safe,
    // although it can cause unnecessary waiting.
    private StampedLock lockFor(UUID objectId) {

        int index = Math.floorMod(
                objectId.hashCode(),
                objectLocks.length
        );

        return objectLocks[index];
    }


    // Initialize all object locks.
    private static StampedLock[] createObjectLocks() {

        StampedLock[] locks = new StampedLock[LOCK_STRIPES];

        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new StampedLock();
        }

        return locks;
    }
}




