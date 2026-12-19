package com.stranger.application.service;

import com.stranger.application.domain.UploadPart;
import com.stranger.application.storage.PartStorageService;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.InputStream;

import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

public class UploadPartsInputStream extends InputStream {

    private final UUID uploadId;
    private final List<UploadPart> parts;
    private final PartStorageService partStorageService;

    private int nextPartIndex = 0;

    private UploadPart currentPart;
    private DigestInputStream currentInput;
    private MessageDigest currentDigest;

    private long currentBytesRead = 0;

    private boolean closed = false;

    private final Runnable afterPartVerified;


    public UploadPartsInputStream(
            UUID uploadId,
            List<UploadPart> parts,
            PartStorageService partStorageService,
            Runnable afterPartVerified
    ) {

        this.uploadId = uploadId;
        this.parts = parts;
        this.partStorageService = partStorageService;
        this.afterPartVerified = afterPartVerified;
    }


    // Read one byte from the combined stream.
    @Override
    public int read() throws IOException {

        byte[] buffer = new byte[1];

        int count = read(buffer, 0, 1);

        return count == -1 ? -1 : buffer[0] & 0xff;
    }


    // Read bytes from the current part.
    @Override
    public int read(byte[] buffer, int offset, int length)
            throws IOException {

        if (closed) {
            throw new IOException("Stream is closed.");
        }

        if (buffer == null) {
            throw new NullPointerException("Buffer cannot be null.");
        }

        if (offset < 0 || length < 0 || length > buffer.length - offset) {
            throw new IndexOutOfBoundsException();
        }

        if (length == 0) {
            return 0;
        }

        while (true) {

            // Open the next part when no current part is available.
            if (currentInput == null) {

                if (!openNextPart()) {
                    return -1;
                }
            }

            int count = currentInput.read(buffer, offset, length);

            if (count != -1) {

                currentBytesRead += count;

                return count;
            }

            // Reached the end of the current part.
            // Verify its contents before moving to the next part.
            verifyCurrentPart();
        }
    }


    // Open the next chunk without opening all chunks simultaneously.
    private boolean openNextPart() throws IOException {

        if (nextPartIndex >= parts.size()) {
            return false;
        }

        currentPart = parts.get(nextPartIndex++);

        Resource resource = partStorageService.loadPart(
                uploadId,
                currentPart.getPartNumber()
        );

        currentDigest = createDigest();

        currentInput = new DigestInputStream(
                resource.getInputStream(),
                currentDigest
        );

        currentBytesRead = 0;

        return true;
    }


    // Verify that the physical chunk matches its database metadata.
    private void verifyCurrentPart() throws IOException {

        currentInput.close();

        String actualChecksum = HexFormat.of()
                .formatHex(currentDigest.digest());

        boolean validSize =
                currentBytesRead == currentPart.getSizeBytes();

        boolean validChecksum = MessageDigest.isEqual(
                currentPart.getChecksumSha256()
                        .getBytes(StandardCharsets.US_ASCII),
                actualChecksum.getBytes(StandardCharsets.US_ASCII)
        );

        // Clear the current stream before reporting an integrity failure.
        currentInput = null;

        if (!validSize || !validChecksum) {

            throw new IOException(
                    "Integrity verification failed for part "
                            + currentPart.getPartNumber()
            );
        }

        currentPart = null;


// Notify the completion service that another chunk was
// successfully processed, allowing it to renew the lease.
        afterPartVerified.run();
    }


    private MessageDigest createDigest() throws IOException {

        try {
            return MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IOException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }


    // Close the currently opened part.
    @Override
    public void close() throws IOException {

        if (!closed) {

            closed = true;

            if (currentInput != null) {
                currentInput.close();
                currentInput = null;
            }
        }
    }
}
