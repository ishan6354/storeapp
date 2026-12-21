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

/**
 * Combines multiple uploaded parts into one continuous InputStream.
 *
 * Only one part is opened at a time. Each part is verified against
 * its stored size and SHA-256 checksum before the next part is opened.
 */
public class UploadPartsInputStream extends InputStream {

    private final UUID uploadId;
    private final List<UploadPart> parts;
    private final PartStorageService partStorageService;
    private final Runnable afterPartVerified;

    // Reusable buffer for calls to read() that request a single byte.
    private final byte[] singleByteBuffer = new byte[1];

    // Index of the next part that needs to be opened.
    private int nextPartIndex = 0;

    // State associated with the currently open part.
    private UploadPart currentPart;
    private DigestInputStream currentInput;
    private MessageDigest currentDigest;
    private long currentBytesRead = 0;

    private boolean closed = false;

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

    /**
     * Reads one byte from the combined stream.
     *
     * Returns -1 when every part has been read.
     */
    @Override
    public int read() throws IOException {

        int count = read(singleByteBuffer, 0, 1);

        // InputStream.read() returns an unsigned byte value between
        // 0 and 255, or -1 when the stream reaches EOF.
        return count == -1 ? -1 : singleByteBuffer[0] & 0xff;
    }

    /**
     * Reads bytes from the current part.
     *
     * When a part reaches EOF, it is verified before the next part
     * is opened. This makes all parts appear as one continuous stream.
     */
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

            // Open another part when there is no active part stream.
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

            // The current part has reached EOF.
            // Verify it before continuing with the next part.
            verifyCurrentPart();
        }
    }

    /**
     * Opens the next uploaded part.
     *
     * Only one part's underlying InputStream is kept open at a time,
     * avoiding the need to open all part files simultaneously.
     */
    private boolean openNextPart() throws IOException {

        if (nextPartIndex >= parts.size()) {
            return false;
        }

        currentPart = parts.get(nextPartIndex++);

        Resource resource = partStorageService.loadPart(
                uploadId,
                currentPart.getPartNumber()
        );

        // Create a fresh digest for this individual part.
        currentDigest = createDigest();

        // DigestInputStream calculates the checksum as bytes are read.
        currentInput = new DigestInputStream(
                resource.getInputStream(),
                currentDigest
        );

        currentBytesRead = 0;

        return true;
    }

    /**
     * Verifies the size and SHA-256 checksum of the completed part.
     */
    private void verifyCurrentPart() throws IOException {

        currentInput.close();

        // Capture the part's information before clearing the state.
        UploadPart verifiedPart = currentPart;

        String actualChecksum = HexFormat.of()
                .formatHex(currentDigest.digest());

        boolean validSize =
                currentBytesRead == verifiedPart.getSizeBytes();

        // Compare the stored and calculated checksums.
        boolean validChecksum = MessageDigest.isEqual(
                verifiedPart.getChecksumSha256()
                        .getBytes(StandardCharsets.US_ASCII),
                actualChecksum.getBytes(StandardCharsets.US_ASCII)
        );

        // Clear the completed part's state before moving forward.
        currentInput = null;
        currentPart = null;
        currentDigest = null;
        currentBytesRead = 0;

        if (!validSize || !validChecksum) {

            throw new IOException(
                    "Integrity verification failed for part "
                            + verifiedPart.getPartNumber()
            );
        }

        // Notify the completion service that another part has
        // passed verification. It uses this callback to renew the lease.
        afterPartVerified.run();
    }

    /**
     * Creates a new SHA-256 digest for an individual part.
     */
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

    /**
     * Closes the currently open part stream.
     */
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