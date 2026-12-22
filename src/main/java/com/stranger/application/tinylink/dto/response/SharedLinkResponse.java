package com.stranger.application.tinylink.dto.response;

import com.stranger.application.tinylink.domain.SharedLink;

import java.time.Instant;
import java.util.UUID;

/**
 * API response returned after creating or retrieving
 * information about a TinyLink sharing link.
 *
 * We return this DTO instead of exposing the JPA entity.
 *
 * This keeps the API response independent of the database
 * implementation.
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

        // Relative URL that can be used to access the shared object.
        String shareUrl

) {

    /**
     * Converts a SharedLink entity into an API response.
     *
     * Keeping this conversion here avoids repeating the same
     * entity-to-response mapping inside controllers.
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

                // The public endpoint will use this short code.
                "/s/" + sharedLink.getShortCode()
        );
    }
}