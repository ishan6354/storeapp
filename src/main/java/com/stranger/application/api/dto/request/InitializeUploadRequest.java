package com.stranger.application.api.dto.request;

public record InitializeUploadRequest(
        String originalFilename,
        String contentType,
        long totalSizeBytes
) {
}
