package com.stranger.application.exception;

/**
 * Indicates that an uploaded image exceeds StoreApp's image-size limit.
 *
 * Unlike temporary upload failures, this rejection is terminal.
 */
public class OversizedImageUploadException extends InvalidUploadException {

    public OversizedImageUploadException(String message) {
        super(message);
    }
}