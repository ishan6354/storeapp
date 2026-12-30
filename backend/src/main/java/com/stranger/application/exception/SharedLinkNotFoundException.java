package com.stranger.application.exception;

/**
 * Indicates that a public sharing link cannot be used.
 *
 * This exception is used when:
 *
 * 1. The short code does not exist.
 * 2. The link has expired.
 * 3. The link has been revoked.
 *
 * We deliberately use the same error message for all three cases.
 * This avoids revealing whether a particular short code exists.
 */
public class SharedLinkNotFoundException extends RuntimeException {

    public SharedLinkNotFoundException() {
        super("Sharing link is unavailable.");
    }
}