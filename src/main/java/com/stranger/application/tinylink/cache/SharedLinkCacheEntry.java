package com.stranger.application.tinylink.cache;

import java.time.Instant;
import java.util.UUID;

/**
 * Represents the information needed to resolve a public sharing link.
 *
 * We cache only the information required by the public download flow.
 *
 * We deliberately do not cache the JPA SharedLink entity itself.
 */
public record SharedLinkCacheEntry(

        // ID of the object associated with this sharing link.
        UUID objectId,

        // Null means the sharing link does not expire.
        Instant expiresAt

) {

    /**
     * Checks whether the cached link has passed its expiration time.
     *
     * Revoked links are evicted when revocation succeeds.
     *
     * @param now current timestamp
     * @return true if the expiration timestamp has not passed
     */
    public boolean isUsableAt(Instant now) {

        return expiresAt == null || expiresAt.isAfter(now);
    }
}