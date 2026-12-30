package com.stranger.application.exception;

import java.util.UUID;

public class UploadSessionExpiredException extends RuntimeException {

    public UploadSessionExpiredException(UUID uploadId) {
        super("Upload session has expired: " + uploadId);
    }
}
