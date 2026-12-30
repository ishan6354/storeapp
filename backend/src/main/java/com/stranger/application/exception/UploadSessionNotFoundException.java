package com.stranger.application.exception;

import java.util.UUID;

public class UploadSessionNotFoundException extends RuntimeException {

    public UploadSessionNotFoundException(UUID uploadId) {
        super("Upload session not found: " + uploadId);
    }
}
