package com.stranger.application.websocket;

import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.exception.UploadSessionNotFoundException;
import com.stranger.application.service.UploadSessionService;

import lombok.RequiredArgsConstructor;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.messaging.access.intercept.MessageAuthorizationContext;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Supplier;


/**
 * Determines whether a user can subscribe to an upload's progress topic.
 *
 * Every upload belongs to one authenticated user.
 *
 * Before accepting a subscription, we verify that the authenticated
 * user owns the upload associated with the requested topic.
 *
 * Example:
 *
 * /topic/uploads/{uploadId}
 */
@Component
@RequiredArgsConstructor
public class UploadSessionSubscriptionAuthorizationManager
        implements AuthorizationManager<MessageAuthorizationContext<?>> {

    private final UploadSessionService uploadSessionService;


    @Override
    public AuthorizationDecision authorize(
            Supplier<? extends Authentication> authenticationSupplier,
            MessageAuthorizationContext<?> context
    ) {

        // Retrieve the authenticated user associated with this WebSocket.
        Authentication authentication = authenticationSupplier.get();

        // Reject anonymous users and unexpected authentication principals.
        if (authentication == null ||
                !authentication.isAuthenticated() ||
                !(authentication.getPrincipal() instanceof StoreAppUserPrincipal principal)) {

            return new AuthorizationDecision(false);
        }

        // Spring Security extracts uploadId from the destination pattern.
        String uploadIdValue = context.getVariables().get("uploadId");

        if (uploadIdValue == null) {
            return new AuthorizationDecision(false);
        }

        // Convert the destination's upload ID into a UUID.
        UUID uploadId;

        try {

            uploadId = UUID.fromString(uploadIdValue);

        } catch (IllegalArgumentException exception) {

            // Invalid upload IDs must never grant access.
            return new AuthorizationDecision(false);
        }

        /*
         * Reuse the existing ownership verification from UploadSessionService.
         *
         * This checks the upload's associated StoredObject.ownerId against
         * the authenticated user's UUID.
         */
        try {

            uploadSessionService.getOwnedUploadSession(
                    uploadId,
                    principal.userId()
            );

            // The authenticated user owns this upload.
            return new AuthorizationDecision(true);

        } catch (UploadSessionNotFoundException exception) {

            // Unknown uploads and uploads owned by other users are denied.
            return new AuthorizationDecision(false);
        }
    }
}