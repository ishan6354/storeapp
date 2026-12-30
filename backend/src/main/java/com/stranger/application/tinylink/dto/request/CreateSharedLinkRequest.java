package com.stranger.application.tinylink.dto.request;

import java.time.Instant;

/**
 * Request body used when creating a new sharing link.
 *
 * Example JSON:
 *
 * {
 *     "expiresAt": "2027-01-01T00:00:00Z"
 * }
 *
 * expiresAt is optional.
 *
 * When it is null, the sharing link does not expire automatically.
 *
 * The service validates that a supplied expiration timestamp
 * is in the future.
 */
public record CreateSharedLinkRequest(

        // Optional expiration timestamp in ISO-8601 format.
        Instant expiresAt

) {
}