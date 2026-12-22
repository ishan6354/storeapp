package com.stranger.application.tinylink.controller;

// Authenticated user information extracted by Spring Security.
import com.stranger.application.authentication.security.StoreAppUserPrincipal;

// Handles sharing-link business operations.
import com.stranger.application.tinylink.service.SharedLinkService;

import lombok.RequiredArgsConstructor;

import org.springframework.http.ResponseEntity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;


/**
 * Exposes the endpoint for revoking TinyLink sharing links.
 *
 * BASE URL:
 *
 * /api/share-links
 *
 * This controller is separate from SharedLinkController because
 * revocation uses a link ID directly rather than an object ID.
 *
 * RESPONSIBILITIES:
 *
 * 1. Receive the revocation request.
 * 2. Extract the authenticated user's ID.
 * 3. Delegate revocation to SharedLinkService.
 * 4. Return HTTP 204 No Content.
 */
@RestController
@RequestMapping("/api/share-links")
@RequiredArgsConstructor
public class SharedLinkRevocationController {

    /*
     * Handles sharing-link revocation and ownership verification.
     */
    private final SharedLinkService sharedLinkService;


    // ============================================================
    // 1. REVOKE SHARING LINK
    // ============================================================

    /**
     * Revokes a sharing link owned by the authenticated user.
     *
     * HTTP:
     *
     * DELETE /api/share-links/{linkId}
     *
     * PROCESS:
     *
     * 1. Extract the link ID from the URL.
     * 2. Extract the authenticated user's ID.
     * 3. Ask SharedLinkService to revoke the link.
     * 4. Return HTTP 204 No Content.
     *
     * @param linkId ID of the sharing link to revoke
     * @param principal authenticated user
     * @return HTTP 204 when revocation succeeds
     */
    @DeleteMapping("/{linkId}")
    public ResponseEntity<Void> revokeLink(

            @PathVariable UUID linkId,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        // Extract the authenticated user's ID.
        UUID ownerId = principal.userId();

        /*
         * Delegate the revocation operation.
         *
         * The service verifies that this user created the link
         * before changing its state.
         */
        sharedLinkService.revokeLink(
                linkId,
                ownerId
        );

        // HTTP 204 indicates successful completion without a body.
        return ResponseEntity.noContent().build();
    }
}