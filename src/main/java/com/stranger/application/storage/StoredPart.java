package com.stranger.application.storage;


public record StoredPart(
        long sizeBytes,
        String checksumSha256
) {
}
