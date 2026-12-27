package com.stranger.application.service;

import com.stranger.application.exception.InvalidUploadException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Centralizes the maximum total upload-size validation.
 *
 * The limit applies to both local uploads and distributed
 * multipart uploads.
 */
@Component
public class UploadSizeValidator {

    private final long maxTotalSizeBytes;

    public UploadSizeValidator(
            @Value("${storeapp.upload.max-total-size-bytes:1073741824}")
            long maxTotalSizeBytes
    ) {
        if (maxTotalSizeBytes <= 0) {
            throw new IllegalStateException(
                    "Maximum total upload size must be greater than zero."
            );
        }

        this.maxTotalSizeBytes = maxTotalSizeBytes;
    }

    /**
     * Validates the declared total size before creating object metadata.
     */
    public void validate(long totalSizeBytes) {

        if (totalSizeBytes <= 0) {
            throw new InvalidUploadException(
                    "File size must be greater than zero."
            );
        }

        if (totalSizeBytes > maxTotalSizeBytes) {
            throw new InvalidUploadException(
                    "File exceeds the maximum allowed upload size of "
                            + maxTotalSizeBytes + " bytes."
            );
        }
    }
}