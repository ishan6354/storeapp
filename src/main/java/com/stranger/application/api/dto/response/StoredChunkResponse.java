package com.stranger.application.api.dto.response;

public record StoredChunkResponse(
        long sizeBytes,
        String checksumSha256
) {
}
