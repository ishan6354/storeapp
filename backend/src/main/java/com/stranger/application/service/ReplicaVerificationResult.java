package com.stranger.application.service;

public enum ReplicaVerificationResult {

    // The chunk exists and its size and checksum match.
    VERIFIED,

    // The storage node explicitly returned HTTP 404.
    MISSING,

    // The chunk exists, but its size or checksum is incorrect.
    CORRUPT,

    // The replica changed while verification was running.
    STALE_RESULT,

    // The storage node is currently unhealthy, so verification was skipped.
    SKIPPED_UNHEALTHY,

    SKIPPED_ALREADY_CLAIMED
}
