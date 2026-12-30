package com.stranger.application.service;

import com.stranger.application.exception.InvalidUploadException;

/**
 * Validates metadata against the database VARCHAR(255) limits.
 */
public final class UploadMetadataValidator {

    public static final int MAX_METADATA_LENGTH = 255;

    private UploadMetadataValidator() {
    }

    public static void validateFilename(String filename) {

        if (filename != null
                && filename.codePointCount(0, filename.length())
                > MAX_METADATA_LENGTH) {

            throw new InvalidUploadException(
                    "Filename cannot exceed 255 characters."
            );
        }
    }

    public static void validateContentType(String contentType) {

        // Content type is nullable in the database.
        if (contentType != null
                && contentType.codePointCount(0, contentType.length())
                > MAX_METADATA_LENGTH) {

            throw new InvalidUploadException(
                    "Content type cannot exceed 255 characters."
            );
        }
    }
}