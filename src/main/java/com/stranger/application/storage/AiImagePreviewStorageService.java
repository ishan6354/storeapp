package com.stranger.application.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.nio.file.*;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.time.Instant;
import java.util.*;

/**
 * Stores temporary generated image previews in shared filesystem storage.
 *
 * Preview files are deliberately kept separate from permanent objects.
 *
 * PROCESS
 *
 * 1. A worker writes generated PNG bytes into a unique staging file.
 * 2. The worker verifies that it still owns its AI job lease.
 * 3. The staging file is atomically published under the preview UUID.
 * 4. PostgreSQL records the corresponding preview metadata.
 *
 * Staging files are unique to a worker attempt. Therefore, a stale
 * worker cannot overwrite another attempt's staging file.
 *
 * The caller must perform lease verification before publishing.
 */
@Service
public class AiImagePreviewStorageService {

    private final Path rootDirectory;

    private final long maximumPreviewBytes;

    public AiImagePreviewStorageService(
            @Value("${storeapp.storage.preview-root:./data/previews}")
            String previewRoot,

            @Value("${storeapp.storage.preview-max-bytes:20971520}")
            long maximumPreviewBytes
    ) throws IOException {

        if (maximumPreviewBytes <= 0) {
            throw new IllegalArgumentException(
                    "Maximum preview size must be positive."
            );
        }

        this.rootDirectory = Path.of(previewRoot)
                .toAbsolutePath()
                .normalize();

        this.maximumPreviewBytes = maximumPreviewBytes;

        Files.createDirectories(this.rootDirectory);
    }

    /**
     * Writes generated image bytes into a unique staging file.
     *
     * The input stream remains owned by the caller.
     *
     * The SHA-256 checksum is calculated while writing the file.
     */
    public StagedPreview stage(
            UUID previewId,
            UUID leaseToken,
            InputStream input
    ) throws IOException {

        Objects.requireNonNull(previewId, "Preview ID is required.");
        Objects.requireNonNull(leaseToken, "Lease token is required.");
        Objects.requireNonNull(input, "Preview input stream is required.");

        MessageDigest digest;

        try {
            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }

        // Create a unique filename for this worker attempt.
        Path stagingFile = Files.createTempFile(
                rootDirectory,
                previewId + "-" + leaseToken + "-",
                ".part"
        );

        boolean completed = false;

        long totalBytes = 0;

        try {

            try (OutputStream output = Files.newOutputStream(
                    stagingFile,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING
            )) {

                // Keep the caller-owned input stream open.
                DigestInputStream digestInput =
                        new DigestInputStream(input, digest);

                byte[] buffer = new byte[8192];

                int bytesRead;

                while ((bytesRead = digestInput.read(buffer)) != -1) {

                    if (bytesRead == 0) {
                        continue;
                    }

                    if (totalBytes > maximumPreviewBytes - bytesRead) {

                        throw new IOException(
                                "Generated preview exceeds the configured size limit."
                        );
                    }

                    output.write(buffer, 0, bytesRead);

                    totalBytes += bytesRead;
                }
            }

            if (totalBytes == 0) {
                throw new IOException(
                        "Generated preview is empty."
                );
            }

            String checksum = HexFormat.of().formatHex(
                    digest.digest()
            );

            completed = true;

            return new StagedPreview(
                    previewId,
                    leaseToken,
                    stagingFile,
                    totalBytes,
                    checksum
            );

        } finally {

            if (!completed) {
                Files.deleteIfExists(stagingFile);
            }
        }
    }

    /**
     * Atomically publishes a staged preview.
     *
     * IMPORTANT:
     *
     * The caller must first verify the current worker lease
     * while holding the corresponding AI job database lock.
     *
     * The destination filename is derived exclusively from a UUID.
     */
    public void publish(StagedPreview stagedPreview)
            throws IOException {

        Objects.requireNonNull(
                stagedPreview,
                "Staged preview cannot be null."
        );

        Path stagingFile = stagedPreview.stagingFile;

        Path destination = getPreviewPath(
                stagedPreview.previewId
        );

        if (!stagingFile.toAbsolutePath().normalize()
                .startsWith(rootDirectory)) {
            throw new IOException(
                    "Staging file is outside the preview storage directory."
            );
        }

        if (!Files.isRegularFile(stagingFile)) {
            throw new IOException(
                    "Staged preview file does not exist."
            );
        }

        // Never replace an already-published preview.
        Files.move(stagingFile, destination);
    }

    /**
     * Opens an existing published preview as a Spring Resource.
     */
    public Resource load(UUID previewId) throws IOException {

        Path previewPath = getPreviewPath(previewId);

        if (!Files.isRegularFile(previewPath)) {

            throw new IOException(
                    "Preview file does not exist."
            );
        }

        return new FileSystemResource(previewPath);
    }

    /**
     * Returns the path of a published preview.
     *
     * The method is package-private so callers cannot supply arbitrary
     * filesystem paths.
     */
    Path getPreviewPath(UUID previewId) {

        Objects.requireNonNull(
                previewId,
                "Preview ID cannot be null."
        );

        Path path = rootDirectory
                .resolve(previewId + ".png")
                .normalize();

        if (!path.startsWith(rootDirectory)) {
            throw new IllegalArgumentException(
                    "Invalid preview identifier."
            );
        }

        return path;
    }

    /**
     * Deletes a published preview.
     *
     * Missing files are treated as already cleaned up.
     */
    public void delete(UUID previewId) throws IOException {

        Files.deleteIfExists(
                getPreviewPath(previewId)
        );
    }

    /**
     * Deletes a staging file belonging to one worker attempt.
     */
    public void discardStaged(StagedPreview stagedPreview)
            throws IOException {

        if (stagedPreview == null) {
            return;
        }

        Path stagingFile = stagedPreview.stagingFile
                .toAbsolutePath()
                .normalize();

        if (!stagingFile.startsWith(rootDirectory)) {
            throw new IOException(
                    "Staging file is outside the preview storage directory."
            );
        }

        Files.deleteIfExists(stagingFile);
    }

    /**
     * Removes abandoned staging files older than the supplied cutoff.
     *
     * A staging file is unique to one worker attempt. The caller must
     * provide a conservative cutoff so active attempts are not removed.
     */
    public int deleteStaleStagingFiles(Instant cutoff) throws IOException {

        Objects.requireNonNull(cutoff, "Cleanup cutoff cannot be null.");

        int deletedCount = 0;

        try (DirectoryStream<Path> files =
                     Files.newDirectoryStream(rootDirectory, "*.part")) {

            for (Path file : files) {

                try {

                    if (!Files.isRegularFile(file)) {
                        continue;
                    }

                    Instant lastModified =
                            Files.getLastModifiedTime(file).toInstant();

                    if (lastModified.isBefore(cutoff)
                            && Files.deleteIfExists(file)) {

                        deletedCount++;
                    }

                } catch (NoSuchFileException ignored) {
                    // Another coordinator may have removed this file.
                }
            }
        }

        return deletedCount;
    }


    /**
     * Finds old published PNG files whose database records may be missing.
     *
     * This method only identifies candidates. The lifecycle service must
     * check PostgreSQL before deleting any returned preview.
     */
    public List<UUID> findStalePublishedPreviewIds(Instant cutoff)
            throws IOException {

        Objects.requireNonNull(cutoff, "Cleanup cutoff cannot be null.");

        List<UUID> previewIds = new ArrayList<>();

        try (DirectoryStream<Path> files =
                     Files.newDirectoryStream(rootDirectory, "*.png")) {

            for (Path file : files) {

                try {

                    if (!Files.isRegularFile(file)) {
                        continue;
                    }

                    Instant lastModified =
                            Files.getLastModifiedTime(file).toInstant();

                    if (!lastModified.isBefore(cutoff)) {
                        continue;
                    }

                    String filename = file.getFileName().toString();

                    String idWithoutExtension = filename.substring(
                            0,
                            filename.length() - ".png".length()
                    );

                    try {
                        previewIds.add(UUID.fromString(idWithoutExtension));

                    } catch (IllegalArgumentException ignored) {
                        // Ignore PNG files that are not named with a preview UUID.
                    }

                } catch (NoSuchFileException ignored) {
                    // Another coordinator may have removed this file.
                }
            }
        }

        return previewIds;
    }

    /**
     * Metadata returned after a successful staging operation.
     *
     * The staging path is not supplied by an external client.
     */
    public static final class StagedPreview {

        private final UUID previewId;

        private final UUID leaseToken;

        private final Path stagingFile;

        private final long sizeBytes;

        private final String checksumSha256;

        private StagedPreview(
                UUID previewId,
                UUID leaseToken,
                Path stagingFile,
                long sizeBytes,
                String checksumSha256
        ) {

            this.previewId = previewId;
            this.leaseToken = leaseToken;
            this.stagingFile = stagingFile;
            this.sizeBytes = sizeBytes;
            this.checksumSha256 = checksumSha256;
        }

        public UUID getPreviewId() {
            return previewId;
        }

        public UUID getLeaseToken() {
            return leaseToken;
        }

        public long getSizeBytes() {
            return sizeBytes;
        }

        public String getChecksumSha256() {
            return checksumSha256;
        }
    }
}