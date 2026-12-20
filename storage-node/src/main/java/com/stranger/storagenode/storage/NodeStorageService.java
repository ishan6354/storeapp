package com.stranger.storagenode.storage;

import com.stranger.storagenode.exception.ChunkConflictException;
import com.stranger.storagenode.exception.ChunkNotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class NodeStorageService {

    private final Path rootDirectory;

    public NodeStorageService(
            @Value("${storeapp.storage.root}") String storageRoot
    ) throws IOException {

        // Resolve the configured storage directory.
        this.rootDirectory = Path.of(storageRoot)
                .toAbsolutePath()
                .normalize();

        // Create the directory if it doesn't already exist.
        Files.createDirectories(rootDirectory);
    }
    public StoredChunk store(
            UUID objectId,
            int chunkNumber,
            InputStream input
    ) throws IOException {

        validateChunkNumber(chunkNumber);

        // Create a separate directory for each object.
        Path objectDirectory = rootDirectory.resolve(objectId.toString());

        Files.createDirectories(objectDirectory);

        Path chunkPath = getChunkPath(objectId, chunkNumber);

        Path temporaryPath = null;

        // Create a temporary file first instead of writing directly
        // to the final chunk location.
        try (InputStream source = input) {

            temporaryPath = Files.createTempFile(
                    objectDirectory,
                    ".chunk-" + chunkNumber + "-",
                    ".tmp"
            );

            // Calculate SHA-256 while writing the incoming data.
            MessageDigest digest = createSha256Digest();

            long sizeBytes = 0;

            try (
                    OutputStream output = Files.newOutputStream(
                            temporaryPath,
                            StandardOpenOption.WRITE,
                            StandardOpenOption.TRUNCATE_EXISTING
                    )
            ) {

                DigestInputStream digestInput =
                        new DigestInputStream(source, digest);

                byte[] buffer = new byte[8192];

                int bytesRead;

                while ((bytesRead = digestInput.read(buffer)) != -1) {

                    output.write(buffer, 0, bytesRead);

                    sizeBytes += bytesRead;
                }
            }

            // Calculate metadata for the incoming chunk.
            StoredChunk incomingChunk = new StoredChunk(
                    sizeBytes,
                    HexFormat.of().formatHex(digest.digest())
            );

            try {

                // Move the completed temporary file to its final location.
                // Without REPLACE_EXISTING, an existing chunk is preserved.
                Files.move(temporaryPath, chunkPath);

                return incomingChunk;

            } catch (FileAlreadyExistsException exception) {

                // The chunk already exists. Calculate the metadata of
                // the existing file before deciding whether this is a retry.
                StoredChunk existingChunk = calculateMetadata(chunkPath);

                boolean sameSize =
                        incomingChunk.sizeBytes() == existingChunk.sizeBytes();

                boolean sameChecksum =
                        incomingChunk.checksumSha256().equals(
                                existingChunk.checksumSha256()
                        );

                if (sameSize && sameChecksum) {

                    // Identical contents: treat this as a successful retry.
                    return existingChunk;
                }

                // Different contents: reject the conflicting request.
                throw new ChunkConflictException(
                        "A chunk with different contents already exists."
                );
            }

        } finally {

            // Remove the temporary file whether storage succeeded or failed.
            if (temporaryPath != null) {
                Files.deleteIfExists(temporaryPath);
            }
        }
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

            // Obtain information about the filesystem containing our storage root.
            FileStore fileStore = Files.getFileStore(rootDirectory);

            // Calculate how much disk space is currently available.
            usableSpaceBytes = fileStore.getUsableSpace();

            // Create a small temporary file inside the actual storage directory.
            // This verifies that the node can perform filesystem writes.
            probeFile = Files.createTempFile(
                    rootDirectory,
                    ".storix-health-",
                    ".tmp"
            );

            // Remove the temporary probe file immediately.
            Files.delete(probeFile);

            probeFile = null;

            // Check whether the filesystem has enough remaining capacity.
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

            // Both filesystem writing and available capacity are satisfactory.
            return new StorageReadiness(
                    true,
                    true,
                    usableSpaceBytes,
                    "Storage filesystem is ready."
            );

        } catch (IOException exception) {

            // If the health check created a temporary file but failed to
            // remove it, make another attempt to clean it up.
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
                    "Storage filesystem check failed: " + exception.getMessage()
            );
        }
    }

    private StoredChunk calculateMetadata(Path filePath) throws IOException {

        // Create a fresh SHA-256 digest for the existing file.
        MessageDigest digest = createSha256Digest();

        long sizeBytes = 0;

        // Read the existing chunk without loading it entirely into memory.
        try (
                InputStream input = Files.newInputStream(filePath);
                DigestInputStream digestInput =
                        new DigestInputStream(input, digest)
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


    public Resource load(
            UUID objectId,
            int chunkNumber
    ) {

        validateChunkNumber(chunkNumber);

        Path chunkPath = getChunkPath(objectId, chunkNumber);

        // Return HTTP 404 when the requested chunk does not exist.
        if (!Files.isRegularFile(chunkPath)) {
            throw new ChunkNotFoundException(objectId, chunkNumber);
        }

        // Return a Spring Resource so the API can stream the chunk.
        return new FileSystemResource(chunkPath);
    }

    public void delete(
            UUID objectId,
            int chunkNumber
    ) throws IOException {

        // Validate the chunk number before resolving its filesystem path.
        validateChunkNumber(chunkNumber);

        // Resolve the physical location of this chunk.
        Path chunkPath = getChunkPath(objectId, chunkNumber);

        // Delete the chunk if it exists.
        // Returns false instead of throwing an exception if already absent.
        Files.deleteIfExists(chunkPath);
    }

    public void deleteObject(UUID objectId) throws IOException {

        // Resolve the directory containing all chunks belonging to this object.
        Path objectDirectory = rootDirectory
                .resolve(objectId.toString())
                .normalize();

        // Ensure the resolved directory remains inside our storage root.
        if (!objectDirectory.startsWith(rootDirectory)
                || objectDirectory.equals(rootDirectory)) {

            throw new IllegalArgumentException(
                    "Invalid object storage directory."
            );
        }

        // Make deletion idempotent: an already deleted object is a success.
        if (!Files.exists(objectDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        // Walk through the entire object directory.
        // Reverse ordering ensures files are deleted before their parent directories.
        try (var paths = Files.walk(objectDirectory)) {

            for (Path path : paths
                    .sorted(Comparator.reverseOrder())
                    .toList()) {

                // Delete each file and directory.
                Files.deleteIfExists(path);
            }
        }
    }

    private Path getChunkPath(UUID objectId, int chunkNumber) {

        // Construct a deterministic path using the object ID and chunk number.
        Path chunkPath = rootDirectory
                .resolve(objectId.toString())
                .resolve("chunk-" + chunkNumber + ".bin")
                .normalize();

        // Ensure the resolved path remains inside our storage directory.
        if (!chunkPath.startsWith(rootDirectory)) {
            throw new IllegalArgumentException("Invalid chunk storage path.");
        }

        return chunkPath;
    }

    private void validateChunkNumber(int chunkNumber) {

        if (chunkNumber < 1) {
            throw new IllegalArgumentException(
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
}
