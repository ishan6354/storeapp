package com.stranger.storagenode.storage;

public record StoredChunk(
        long sizeBytes,
        String checksumSha256
) {
}

