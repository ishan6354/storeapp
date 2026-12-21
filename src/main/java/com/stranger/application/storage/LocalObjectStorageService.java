package com.stranger.application.storage;

// Reads the storage root directory from application configuration.
import org.springframework.beans.factory.annotation.Value;

// Allows filesystem paths to be returned as Spring resources.
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import org.springframework.stereotype.Service;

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


/**
 * Handles local filesystem operations for stored objects.
 *
 * WHY THIS CLASS EXISTS
 *
 * StoreApp supports two storage modes:
 *
 * LOCAL:
 * The complete object is stored on the coordinator's filesystem.
 *
 * DISTRIBUTED:
 * The object is divided into chunks and stored across storage nodes.
 *
 * This service implements the LOCAL storage operations.
 *
 *
 * STORAGE LOCATION
 *
 * The root directory is configured using:
 *
 * storeapp.storage.root
 *
 * Default:
 * ./data/objects
 *
 * Each object is stored in a file named after its UUID.
 *
 * Example:
 *
 * data/objects/
 *     123e4567-e89b-12d3-a456-426614174000
 *
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Store an uploaded object.
 * 2. Load an existing object as a Spring Resource.
 * 3. Delete an object.
 * 4. Calculate an object's SHA-256 checksum.
 * 5. Generate safe filesystem paths using object UUIDs.
 *
 *
 * STREAMING
 *
 * Files are processed through InputStream and OutputStream.
 *
 * This avoids loading an entire large file into application memory.
 *
 *
 * CHECKSUM VERIFICATION
 *
 * During upload, the service calculates SHA-256 while writing
 * the incoming data to disk.
 *
 * During download, ObjectService calculates the checksum again
 * and compares it with the checksum stored in PostgreSQL.
 */
@Service
public class LocalObjectStorageService {

    /*
     * Absolute, normalized directory where local objects are stored.
     *
     * Every object's UUID is resolved relative to this directory.
     */
    private final Path rootDirectory;


    /**
     * Initializes local object storage.
     *
     * The constructor:
     *
     * 1. Reads the configured storage directory.
     * 2. Converts it into an absolute normalized path.
     * 3. Creates the directory if it does not already exist.
     *
     * Creating the directory during initialization ensures that
     * local storage is ready before upload operations begin.
     *
     * @param rootDirectory configured local storage directory
     * @throws IOException if the directory cannot be created
     */
    public LocalObjectStorageService(
            @Value("${storeapp.storage.root:./data/objects}")
            String rootDirectory
    ) throws IOException {

        /*
         * Convert the configured path into an absolute path.
         *
         * normalize() removes unnecessary path elements such as
         * "." and redundant ".." segments.
         */
        this.rootDirectory = Path.of(rootDirectory)
                .toAbsolutePath()
                .normalize();


        // Create the storage directory if it does not exist.
        Files.createDirectories(this.rootDirectory);
    }


    // ============================================================
    // 1. STORE OBJECT
    // ============================================================

    /**
     * Stores an object received through an InputStream.
     *
     * The method also calculates the object's SHA-256 checksum
     * while writing its contents to disk.
     *
     *
     * PROCESS
     *
     * 1. Generate the destination path using the object UUID.
     * 2. Initialize SHA-256.
     * 3. Create a new destination file.
     * 4. Read the input stream through DigestInputStream.
     * 5. Write every received byte to the destination file.
     * 6. Return the final SHA-256 checksum.
     *
     *
     * FAILURE HANDLING
     *
     * If file writing fails after the destination has been created,
     * the incomplete file is removed.
     *
     * If cleanup also fails, that exception is attached to the
     * original exception as a suppressed exception.
     *
     *
     * IMPORTANT:
     *
     * The input stream belongs to the caller.
     *
     * This method does not close it.
     * The caller is responsible for closing the input stream.
     *
     * CREATE_NEW prevents overwriting an existing object.
     *
     * @param objectId unique identifier of the object
     * @param input incoming object data
     * @return SHA-256 checksum represented as a hexadecimal string
     * @throws IOException if the object cannot be stored
     */
    public String store(
            UUID objectId,
            InputStream input
    ) throws IOException {

        /*
         * STEP 1: Generate the destination path.
         *
         * Example:
         *
         * Root:
         * E:/storeapp/data/objects
         *
         * Object ID:
         * 123e4567-e89b-12d3-a456-426614174000
         *
         * Destination:
         * E:/storeapp/data/objects/123e4567-e89b-12d3-a456-426614174000
         */
        Path destination = getObjectPath(objectId);


        /*
         * STEP 2: Initialize the SHA-256 digest.
         *
         * MessageDigest performs the actual cryptographic hashing.
         */
        MessageDigest digest;

        try {

            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            /*
             * SHA-256 is supported by standard Java installations.
             *
             * Its absence indicates an unexpected runtime problem.
             */
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }


        /*
         * Track whether this operation successfully created
         * the destination file.
         *
         * This is important for safe cleanup.
         *
         * If CREATE_NEW fails because the file already exists,
         * created remains false and the existing file is preserved.
         */
        boolean created = false;


        try (

                /*
                 * STEP 3: Create a new file and open it for writing.
                 *
                 * CREATE_NEW:
                 * Fails if the destination already exists.
                 *
                 * WRITE:
                 * Opens the file for writing.
                 */
                OutputStream output = Files.newOutputStream(
                        destination,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE
                )

        ) {

            // The destination file has now been created successfully.
            created = true;


            /*
             * STEP 4: Wrap the input stream with DigestInputStream.
             *
             * Every byte read through this wrapper automatically
             * contributes to the SHA-256 digest.
             *
             * The underlying input stream is not separately closed
             * because ownership remains with the caller.
             */
            DigestInputStream digestInput =
                    new DigestInputStream(input, digest);


            /*
             * STEP 5: Transfer the uploaded data to the destination.
             *
             * transferTo() repeatedly reads from digestInput
             * and writes the resulting bytes to output.
             *
             * While this happens, DigestInputStream updates
             * the SHA-256 digest automatically.
             */
            digestInput.transferTo(output);


        } catch (IOException exception) {

            /*
             * FILE STORAGE FAILED.
             *
             * Remove the incomplete file only if this operation
             * successfully created it.
             *
             * This prevents accidental deletion of an object
             * that existed before the current operation.
             */
            if (created) {

                try {

                    Files.deleteIfExists(destination);

                } catch (IOException cleanupException) {

                    /*
                     * Preserve the original storage exception.
                     *
                     * The cleanup failure is attached to it so
                     * both problems remain available for debugging.
                     */
                    exception.addSuppressed(cleanupException);
                }
            }


            // Propagate the original storage failure.
            throw exception;
        }


        /*
         * STEP 6: Finalize the SHA-256 calculation.
         *
         * digest.digest() returns the final checksum bytes.
         *
         * HexFormat converts those bytes into a hexadecimal string.
         *
         * SHA-256 produces:
         *
         * 32 bytes = 64 hexadecimal characters.
         */
        return HexFormat.of().formatHex(
                digest.digest()
        );
    }


    // ============================================================
    // 2. LOAD OBJECT
    // ============================================================

    /**
     * Loads an existing local object as a Spring Resource.
     *
     * A Resource provides a common abstraction for accessing
     * files and other data sources.
     *
     * The returned FileSystemResource represents the actual
     * filesystem file without loading its contents into memory.
     *
     *
     * PROCESS
     *
     * 1. Generate the object's filesystem path.
     * 2. Verify that the path points to a regular file.
     * 3. Return the file wrapped in FileSystemResource.
     *
     * @param objectId unique identifier of the object
     * @return Spring Resource representing the stored file
     * @throws IOException if the file does not exist or cannot be accessed
     */
    public Resource load(UUID objectId) throws IOException {

        // Resolve the UUID to its corresponding filesystem path.
        Path objectPath = getObjectPath(objectId);


        /*
         * Confirm that the path points to an existing regular file.
         *
         * A directory or nonexistent path cannot be downloaded
         * as a stored object.
         */
        if (!Files.isRegularFile(objectPath)) {

            throw new NoSuchFileException(
                    objectId.toString()
            );
        }


        /*
         * Wrap the filesystem path in Spring's Resource abstraction.
         *
         * This allows controllers and services to work with
         * the file without directly managing filesystem paths.
         */
        return new FileSystemResource(objectPath);
    }


    // ============================================================
    // 3. DELETE OBJECT
    // ============================================================

    /**
     * Deletes a locally stored object.
     *
     * Files.deleteIfExists() makes this operation idempotent.
     *
     * This means that:
     *
     * - If the file exists, it is deleted.
     * - If the file is already absent, no error is raised.
     *
     * @param objectId unique identifier of the object
     * @throws IOException if the existing file cannot be deleted
     */
    public void delete(UUID objectId) throws IOException {

        // Generate the path and delete the file if it exists.
        Files.deleteIfExists(
                getObjectPath(objectId)
        );
    }


    // ============================================================
    // 4. CALCULATE OBJECT CHECKSUM
    // ============================================================

    /**
     * Calculates the SHA-256 checksum of an already stored object.
     *
     * This is primarily used when downloading LOCAL objects.
     *
     * Before returning a file, ObjectService compares this checksum
     * with the checksum originally stored in PostgreSQL.
     *
     *
     * PROCESS
     *
     * 1. Load the file as a Resource.
     * 2. Initialize SHA-256.
     * 3. Open the file's input stream.
     * 4. Wrap the stream with DigestInputStream.
     * 5. Read every byte while updating the digest.
     * 6. Convert the final digest into hexadecimal.
     *
     *
     * MEMORY EFFICIENCY
     *
     * OutputStream.nullOutputStream() discards the bytes being read.
     *
     * We do not need to store a second copy of the file.
     *
     * This allows large objects to be checksummed without
     * loading their complete contents into RAM.
     *
     * @param objectId unique identifier of the object
     * @return SHA-256 checksum represented as hexadecimal
     * @throws IOException if the file cannot be read
     */
    public String calculateChecksum(UUID objectId) throws IOException {

        // Retrieve the stored file as a Spring Resource.
        Resource resource = load(objectId);


        // Initialize SHA-256.
        MessageDigest digest;

        try {

            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            /*
             * SHA-256 should always be available in standard Java.
             *
             * Throw an unchecked exception if the runtime cannot
             * provide the requested algorithm.
             */
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }


        /*
         * Open the file and attach the digest.
         *
         * The input stream is closed automatically after the
         * checksum calculation finishes.
         */
        try (

                InputStream input = new DigestInputStream(
                        resource.getInputStream(),
                        digest
                )

        ) {

            /*
             * Read the entire file so every byte contributes
             * to the SHA-256 checksum.
             *
             * nullOutputStream() discards the bytes instead
             * of writing them to another file or memory buffer.
             */
            input.transferTo(
                    OutputStream.nullOutputStream()
            );
        }


        // Finalize the digest and return its hexadecimal representation.
        return HexFormat.of().formatHex(
                digest.digest()
        );
    }


    // ============================================================
    // 5. GENERATE OBJECT PATH
    // ============================================================

    /**
     * Generates the filesystem path corresponding to an object UUID.
     *
     * EXAMPLE
     *
     * Root directory:
     * E:/storeapp/data/objects
     *
     * Object ID:
     * 123e4567-e89b-12d3-a456-426614174000
     *
     * Generated path:
     * E:/storeapp/data/objects/123e4567-e89b-12d3-a456-426614174000
     *
     *
     * PATH SAFETY
     *
     * The filename is generated from a UUID rather than a
     * client-provided filename.
     *
     * This prevents uploaded filenames from directly controlling
     * the filesystem path.
     *
     * normalize() removes unnecessary path elements.
     *
     * This method only generates a path.
     * It does not create a file or directory.
     *
     * @param objectId unique identifier of the object
     * @return normalized absolute filesystem path
     */
    private Path getObjectPath(UUID objectId) {

        return rootDirectory
                .resolve(objectId.toString())
                .normalize();
    }
}