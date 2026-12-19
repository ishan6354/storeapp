package com.stranger.storagenode.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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

        // Generate the chunk's filesystem path.
        Path chunkPath = getChunkPath(objectId, chunkNumber);

        // Initialize SHA-256 so we can calculate the checksum while writing.
        MessageDigest digest = createSha256Digest();

        long sizeBytes = 0;
        boolean fileCreated = false;

        try {
            // CREATE_NEW prevents an existing chunk from being overwritten.
            OutputStream output = Files.newOutputStream(
                    chunkPath,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE
            );

            fileCreated = true;

            try (
                    output;
                    DigestInputStream digestInput =
                            new DigestInputStream(input, digest)
            ) {

                // Use a fixed-size buffer instead of loading the entire chunk
                // into memory.
                byte[] buffer = new byte[8192];

                int bytesRead;

                while ((bytesRead = digestInput.read(buffer)) != -1) {

                    output.write(buffer, 0, bytesRead);

                    // Track the actual number of bytes written.
                    sizeBytes += bytesRead;
                }
            }

        } catch (IOException | RuntimeException exception) {

            // Clean up an incomplete file if this request created it.
            if (fileCreated) {
                try {
                    Files.deleteIfExists(chunkPath);
                } catch (IOException cleanupException) {
                    exception.addSuppressed(cleanupException);
                }
            }

            throw exception;
        }

        // Convert the SHA-256 digest into a hexadecimal string.
        String checksum = HexFormat.of().formatHex(digest.digest());

        return new StoredChunk(sizeBytes, checksum);
    }

    public Resource load(
            UUID objectId,
            int chunkNumber
    ) throws IOException {

        validateChunkNumber(chunkNumber);

        Path chunkPath = getChunkPath(objectId, chunkNumber);

        // Make sure the requested chunk exists.
        if (!Files.isRegularFile(chunkPath)) {
            throw new FileNotFoundException(
                    "Chunk " + chunkNumber + " was not found for object " + objectId
            );
        }

        // Return a Spring Resource so the API can stream the chunk.
        return new FileSystemResource(chunkPath);
    }

    public void delete(
            UUID objectId,
            int chunkNumber
    ) throws IOException {

        validateChunkNumber(chunkNumber);

        Path chunkPath = getChunkPath(objectId, chunkNumber);

        // Safe to call even if the chunk has already been deleted.
        Files.deleteIfExists(chunkPath);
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
