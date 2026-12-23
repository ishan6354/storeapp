package com.stranger.application.tinylink.controller;

// Authenticated user information extracted by Spring Security.
import com.stranger.application.authentication.security.StoreAppUserPrincipal;

// Request DTO received from the client.
import com.stranger.application.tinylink.dto.request.CreateSharedLinkRequest;

// Response DTO returned to the client.
import com.stranger.application.tinylink.dto.response.SharedLinkResponse;

// JPA entity returned by the business service.
import com.stranger.application.tinylink.domain.SharedLink;

// Handles TinyLink sharing-link creation and management.
import com.stranger.application.tinylink.service.SharedLinkService;

import lombok.RequiredArgsConstructor;

import org.springframework.http.ResponseEntity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;
import java.util.UUID;


/**
 * Exposes HTTP endpoints for managing TinyLink sharing links.
 *
 * BASE URL:
 *
 * /api/objects/{objectId}/share-links
 *
 *
 * RESPONSIBILITIES:
 *
 * 1. Receive HTTP requests related to sharing links.
 * 2. Extract the authenticated user's identity.
 * 3. Pass request information to SharedLinkService.
 * 4. Convert the resulting entity into an API response.
 * 5. Construct the appropriate HTTP response.
 *
 *
 * IMPORTANT:
 *
 * This controller does not:
 *
 * - Verify object ownership directly.
 * - Generate short codes.
 * - Execute database queries.
 * - Handle object downloads.
 *
 * Those responsibilities belong to the service layer.
 */
@RestController
@RequestMapping("/api/objects/{objectId}/share-links")
@RequiredArgsConstructor
public class SharedLinkController {

    /*
     * Handles sharing-link creation and its business rules.
     *
     * Lombok generates a constructor for this final field.
     * Spring uses that constructor to inject SharedLinkService.
     */
    private final SharedLinkService sharedLinkService;


    // ============================================================
    // 1. CREATE SHARING LINK
    // ============================================================

    /**
     * Creates a public sharing link for an existing StoreApp object.
     *
     * HTTP:
     *
     * POST /api/objects/{objectId}/share-links
     *
     *
     * REQUEST BODY:
     *
     * {
     *     "expiresAt": "2027-01-01T00:00:00Z"
     * }
     *
     * expiresAt is optional.
     *
     *
     * PROCESS:
     *
     * 1. Extract the object ID from the URL.
     * 2. Extract the authenticated user's ID.
     * 3. Read the optional expiration timestamp.
     * 4. Delegate link creation to SharedLinkService.
     * 5. Convert the resulting entity into SharedLinkResponse.
     * 6. Return HTTP 201 Created.
     *
     *
     * SECURITY:
     *
     * The owner ID comes from the authenticated principal.
     *
     * We never accept the owner ID from the request body because
     * a client must not be allowed to create sharing links
     * on behalf of another user.
     *
     * SharedLinkService performs the actual ownership check.
     *
     * @param objectId ID of the object being shared
     * @param request optional link expiration information
     * @param principal authenticated user
     * @return newly created sharing-link information
     */
    @PostMapping
    public ResponseEntity<SharedLinkResponse> createLink(

            @PathVariable UUID objectId,

            @RequestBody(required = false)
            CreateSharedLinkRequest request,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        /*
         * Extract the authenticated user's ID.
         *
         * We do not trust a user ID supplied by the client.
         */
        UUID ownerId = principal.userId();


        /*
         * Extract the optional expiration timestamp.
         *
         * When the client sends no request body, expiresAt remains null.
         */
        var expiresAt = request == null
                ? null
                : request.expiresAt();


        /*
         * STEP 1: CREATE THE SHARING LINK.
         *
         * SharedLinkService handles:
         *
         * - Object ownership verification.
         * - Object ACTIVE status verification.
         * - Expiration validation.
         * - Short-code generation.
         * - Database persistence.
         */
        SharedLink sharedLink = sharedLinkService.createLink(
                objectId,
                ownerId,
                expiresAt
        );


        /*
         * STEP 2: CONVERT THE ENTITY INTO A RESPONSE DTO.
         *
         * We avoid returning the JPA entity directly.
         */
        SharedLinkResponse response =
                SharedLinkResponse.from(sharedLink);


        /*
         * STEP 3: CONSTRUCT THE LOCATION HEADER.
         *
         * HTTP 201 Created indicates that a new resource
         * was successfully created.
         *
         * The Location header points to the public sharing URL.
         *
         * The public GET /s/{code} endpoint will be implemented
         * in a later step.
         */
        URI location = URI.create(response.shareUrl());


        // Return the created link and its location.
        return ResponseEntity
                .created(location)
                .body(response);
    }

    // ============================================================
    // 2. LIST SHARING LINKS
    // ============================================================

    /**
     * Retrieves all sharing links created by the authenticated
     * user for a particular object.
     *
     * HTTP:
     *
     * GET /api/objects/{objectId}/share-links
     *
     * PROCESS:
     *
     * 1. Extract the object ID from the URL.
     * 2. Extract the authenticated user's ID.
     * 3. Retrieve the sharing links through SharedLinkService.
     * 4. Convert each entity into a response DTO.
     * 5. Return HTTP 200 OK.
     *
     * An empty list is returned when the object has no
     * sharing links.
     *
     * @param objectId ID of the object
     * @param principal authenticated user
     * @return sharing links belonging to the authenticated user
     */
    @GetMapping
    public ResponseEntity<List<SharedLinkResponse>> listLinks(

            @PathVariable UUID objectId,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        // Extract the authenticated user's ID.
        UUID ownerId = principal.userId();

        /*
         * Retrieve the sharing links.
         *
         * The service verifies object ownership before
         * retrieving any sharing-link records.
         */
        List<SharedLink> sharedLinks =
                sharedLinkService.listLinks(
                        objectId,
                        ownerId
                );

        /*
         * Convert every JPA entity into an API response DTO.
         *
         * stream() processes the list without modifying
         * the original collection.
         *
         * toList() collects the converted responses into a List.
         */
        List<SharedLinkResponse> responses = sharedLinks.stream()
                .map(SharedLinkResponse::from)
                .toList();

        // Return HTTP 200 with the resulting list.
        return ResponseEntity.ok(responses);
    }

    // ============================================================
    // 3. REVOKE SHARING LINK
    // ============================================================

    /**
     * Revokes an existing sharing link.
     *
     * HTTP:
     *
     * DELETE /api/objects/{objectId}/share-links/{linkId}
     *
     * Returns HTTP 204 when revocation succeeds.
     */
    @DeleteMapping("/{linkId}")
    public ResponseEntity<Void> revokeLink(

            @PathVariable UUID objectId,

            @PathVariable UUID linkId,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        // Obtain the owner ID from the authenticated user.
        UUID ownerId = principal.userId();

        // Delegate ownership verification and revocation to the service.
        sharedLinkService.revokeLink(
                objectId,
                linkId,
                ownerId
        );

        // No response body is necessary after successful revocation.
        return ResponseEntity.noContent().build();
    }
}