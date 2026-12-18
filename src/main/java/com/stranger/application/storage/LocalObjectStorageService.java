package com.stranger.application.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class LocalObjectStorageService {

    private final Path rootDirectory;

    public LocalObjectStorageService(
            @Value("${storeapp.storage.root:./data/objects}")
            String rootDirectory
    ) throws IOException {

        this.rootDirectory = Path.of(rootDirectory)
                .toAbsolutePath()
                .normalize();

        Files.createDirectories(this.rootDirectory);
    }

    public String store(UUID objectId, InputStream input) throws IOException {

        // Generate the destination path using the object's UUID.
        // Example: E:/storeapp/data/objects/123e4567-e89b-12d3-a456-426614174000
        Path destination = getObjectPath(objectId);

        // MessageDigest will calculate the SHA-256 checksum.
        MessageDigest digest;

        try {

            // Obtain Java's implementation of SHA-256.
            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            // SHA-256 should be available in standard Java installations.
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable",
                    exception
            );
        }

        // Tracks whether the destination file was successfully created.
        // This helps us decide whether cleanup is necessary if writing fails.
        boolean created = false;

        try (
                // Create a new file and open it for writing.
                // CREATE_NEW prevents accidentally overwriting an existing object.
                OutputStream output = Files.newOutputStream(
                        destination,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE
                )
        ) {

            // The destination file has now been created successfully.
            created = true;

            // Wrap the incoming stream with DigestInputStream.
            // Every byte read from input will automatically update the SHA-256 digest.
            DigestInputStream digestInput =
                    new DigestInputStream(input, digest);

            // Read the uploaded file and write its contents to the destination.
            // While reading, DigestInputStream simultaneously updates the checksum.
            digestInput.transferTo(output);

        } catch (IOException exception) {

            // If writing failed after creating the file, remove the incomplete file.
            if (created) {

                try {
                    Files.deleteIfExists(destination);

                } catch (IOException cleanupException) {

                    // Preserve the original exception while recording the cleanup failure.
                    exception.addSuppressed(cleanupException);
                }
            }

            // Propagate the original failure to the caller.
            throw exception;
        }

        // Finalize SHA-256 and convert the resulting 32 bytes into 64 hexadecimal characters.
        return HexFormat.of().formatHex(digest.digest());
    }

    public void store(UUID objectId, MultipartFile file) throws IOException {

        Path destination = getObjectPath(objectId);

        try (InputStream input = file.getInputStream()) {

            Files.copy(input, destination);

        } catch (IOException exception) {

            try {
                Files.deleteIfExists(destination);
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }

            throw exception;
        }
    }

    // Loads a stored object from the filesystem using its UUID.
    public Resource load(UUID objectId) throws IOException {

        // Resolve the object's UUID to its actual filesystem location.
        // Example: ./data/objects/123e4567-e89b-12d3-a456-426614174000
        Path objectPath = getObjectPath(objectId);

        // Check whether the path exists and points to a regular file.
        // Returns false if the file doesn't exist or the path points to a directory.
        if (!Files.isRegularFile(objectPath)) {

            // Throw an exception indicating that the requested file doesn't exist.
            throw new NoSuchFileException(objectId.toString());
        }

        // Wrap the filesystem path in a Spring Resource.
        // This allows Spring to access the file through its Resource abstraction.
        return new FileSystemResource(objectPath);
    }

    public void delete(UUID objectId) throws IOException {

        Files.deleteIfExists(getObjectPath(objectId));
    }



    // Calculates the SHA-256 checksum of an already stored object.
    public String calculateChecksum(UUID objectId) throws IOException {

        // Load the stored file as a Spring Resource using its UUID.
        Resource resource = load(objectId);

        // MessageDigest will perform the actual SHA-256 hashing.
        MessageDigest digest;

        try {

            // Obtain Java's implementation of the SHA-256 hashing algorithm.
            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            // SHA-256 should be available in standard Java installations.
            // Throw an unchecked exception if the algorithm is unavailable.
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable",
                    exception
            );
        }

        // Open the file and wrap its InputStream with DigestInputStream.
        // DigestInputStream automatically updates the digest whenever bytes are read.
        try (
                InputStream input = new DigestInputStream(
                        resource.getInputStream(),
                        digest
                )
        ) {

            // Read the entire file so every byte contributes to the checksum.
            // nullOutputStream() discards the bytes instead of storing another copy.
            // This avoids loading the entire file into memory.
            input.transferTo(OutputStream.nullOutputStream());
        }

        // Finalize the hashing operation and convert the resulting byte array
        // into a 64-character hexadecimal SHA-256 checksum.
        return HexFormat.of().formatHex(digest.digest());
    }

// rootDirectory = E:/storeapp/data/objects
// objectId = 123e4567-e89b-12d3-a456-426614174000
//
// resolve() combines both paths, producing:
// E:/storeapp/data/objects/123e4567-e89b-12d3-a456-426614174000
//
// normalize() removes unnecessary path elements such as "." and "..".
// This method only generates the path; it does not create a file or directory.
    private Path getObjectPath(UUID objectId) {

        return rootDirectory.resolve(objectId.toString()).normalize();
    }
}