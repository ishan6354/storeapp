package com.stranger.application.tinylink.dto.response;

import com.stranger.application.tinylink.domain.SharedLink;

import java.time.Instant;
import java.util.UUID;

/**
 * API response returned when creating or listing TinyLink
 * sharing links.
 *
 * We return this DTO instead of exposing the JPA entity.
 */
public record SharedLinkResponse(

        // Unique database ID of this sharing link.
        UUID id,

        // ID of the StoreApp object being shared.
        UUID objectId,

        // Short Base62 code used to identify the link.
        String shortCode,

        // Time when the sharing link was created.
        Instant createdAt,

        // Null when the link has no automatic expiration.
        Instant expiresAt,

        // Null when the owner has not revoked the link.
        Instant revokedAt,

        // Relative URL used to access the shared object.
        String shareUrl

) {

    /**
     * Converts a SharedLink entity into an API response.
     *
     * @param sharedLink persisted sharing-link entity
     * @return API response representation
     */
    public static SharedLinkResponse from(SharedLink sharedLink) {

        return new SharedLinkResponse(
                sharedLink.getId(),
                sharedLink.getObjectId(),
                sharedLink.getShortCode(),
                sharedLink.getCreatedAt(),
                sharedLink.getExpiresAt(),

                // Expose the revocation timestamp to the owner.
                sharedLink.getRevokedAt(),

                "/s/" + sharedLink.getShortCode()
        );
    }
}