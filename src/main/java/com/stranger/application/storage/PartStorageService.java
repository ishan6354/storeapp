package com.stranger.application.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class PartStorageService {

    private final Path uploadRootDirectory;
    // Recognizes files created using our part-storage naming convention.
    private static final Pattern PART_FILENAME_PATTERN =
            Pattern.compile("^part-(\\d+)\\.chunk$");

    public Set<Integer> listStoredPartNumbers(UUID uploadId)
            throws IOException {

        // Locate the directory belonging to this upload.
        Path sessionDirectory = getSessionDirectory(uploadId);

        // An upload without a directory has no physically stored parts.
        if (!Files.isDirectory(
                sessionDirectory,
                LinkOption.NOFOLLOW_LINKS
        )) {
            return Set.of();
        }

        Set<Integer> partNumbers = new HashSet<>();

        // Inspect the directory without loading chunk contents into memory.
        try (Stream<Path> paths = Files.list(sessionDirectory)) {

            paths.filter(path -> Files.isRegularFile(
                            path,
                            LinkOption.NOFOLLOW_LINKS
                    ))
                    .forEach(path -> {

                        // Extract the part number from the filename.
                        String filename = path.getFileName().toString();

                        Matcher matcher =
                                PART_FILENAME_PATTERN.matcher(filename);

                        if (matcher.matches()) {

                            try {
                                partNumbers.add(
                                        Integer.parseInt(matcher.group(1))
                                );

                            } catch (NumberFormatException ignored) {
                                // Ignore filenames that cannot represent
                                // a valid integer part number.
                            }
                        }
                    });
        }

        return Set.copyOf(partNumbers);
    }


    public PartStorageService(
            @Value("${storeapp.storage.upload-root:./data/uploads}")
            String uploadRootDirectory
    ) throws IOException {

        this.uploadRootDirectory = Path.of(uploadRootDirectory)
                .toAbsolutePath()
                .normalize();

        Files.createDirectories(this.uploadRootDirectory);
    }


    // Store an individual chunk and calculate its checksum.
    public StoredPart storePart(
            UUID uploadId,
            int partNumber,
            InputStream input
    ) throws IOException {

        if (partNumber < 1) {
            throw new IllegalArgumentException(
                    "Part number must be positive."
            );
        }

        Path sessionDirectory = getSessionDirectory(uploadId);

        Files.createDirectories(sessionDirectory);

        Path destination = getPartPath(uploadId, partNumber);

        MessageDigest digest = createSha256Digest();

        boolean created = false;

        try (OutputStream output = Files.newOutputStream(
                destination,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
        )) {

            created = true;

            // Calculate SHA-256 while copying bytes to disk.
            DigestInputStream digestInput =
                    new DigestInputStream(input, digest);

            long sizeBytes = digestInput.transferTo(output);

            String checksum = HexFormat.of()
                    .formatHex(digest.digest());

            return new StoredPart(sizeBytes, checksum);

        } catch (IOException | RuntimeException exception) {

            // Remove a partially written chunk.
            if (created) {

                try {
                    Files.deleteIfExists(destination);

                } catch (IOException cleanupException) {
                    exception.addSuppressed(cleanupException);
                }
            }

            throw exception;
        }
    }


    // Retrieve a previously stored chunk.
    public Resource loadPart(
            UUID uploadId,
            int partNumber
    ) throws IOException {

        Path partPath = getPartPath(uploadId, partNumber);

        if (!Files.isRegularFile(
                partPath,
                LinkOption.NOFOLLOW_LINKS
        )) {
            throw new NoSuchFileException(partPath.toString());
        }

        return new FileSystemResource(partPath);
    }


    // Delete an individual chunk.
    public void deletePart(
            UUID uploadId,
            int partNumber
    ) throws IOException {

        Files.deleteIfExists(getPartPath(uploadId, partNumber));
    }


    // Delete all temporary chunks belonging to an upload.
    public void deleteUpload(UUID uploadId) throws IOException {

        Path sessionDirectory = getSessionDirectory(uploadId);

        if (!Files.exists(sessionDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        // Delete files before their parent directory.
        try (var paths = Files.walk(sessionDirectory)) {

            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }


    // Build the directory belonging to a particular upload.
    private Path getSessionDirectory(UUID uploadId) {

        return uploadRootDirectory
                .resolve(uploadId.toString())
                .normalize();
    }


    // Build the physical location of an individual chunk.
    private Path getPartPath(UUID uploadId, int partNumber) {

        if (partNumber < 1) {
            throw new IllegalArgumentException(
                    "Part number must be positive."
            );
        }

        return getSessionDirectory(uploadId)
                .resolve("part-" + partNumber + ".chunk")
                .normalize();
    }

    public StoredPart calculatePartMetadata(InputStream input)
            throws IOException {

        // Create a new SHA-256 digest for the incoming data.
        MessageDigest digest = createSha256Digest();

        // Calculate both the size and checksum without writing the
        // incoming retry to disk.
        try (DigestInputStream digestInput =
                     new DigestInputStream(input, digest)) {

            long sizeBytes = digestInput.transferTo(
                    OutputStream.nullOutputStream()
            );

            String checksum = HexFormat.of()
                    .formatHex(digest.digest());

            return new StoredPart(sizeBytes, checksum);
        }
    }


    // Create a SHA-256 digest instance.
    private MessageDigest createSha256Digest() {

        try {

            return MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }
}