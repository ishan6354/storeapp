package com.stranger.application.websocket;

import com.stranger.application.authentication.domain.UserRole;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.exception.UploadSessionNotFoundException;
import com.stranger.application.service.UploadSessionService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.Authentication;

import org.springframework.security.messaging.access.intercept.MessageAuthorizationContext;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


/**
 * Tests upload ownership authorization for WebSocket subscriptions.
 *
 * These tests verify that users can subscribe only to upload-progress
 * topics belonging to their own uploads.
 */
@ExtendWith(MockitoExtension.class)
class UploadSessionSubscriptionAuthorizationManagerTest {

    @Mock
    private UploadSessionService uploadSessionService;

    private UploadSessionSubscriptionAuthorizationManager authorizationManager;

    private final UUID userAId = UUID.randomUUID();

    private final UUID uploadId = UUID.randomUUID();


    @BeforeEach
    void setUp() {

        // Construct the authorization manager with the mocked service.
        authorizationManager =
                new UploadSessionSubscriptionAuthorizationManager(
                        uploadSessionService
                );
    }


    /**
     * Creates an authenticated StoreApp user.
     */
    private StoreAppUserPrincipal createPrincipal(UUID userId) {

        return new StoreAppUserPrincipal(
                userId,
                "user@example.com",
                "encoded-password",
                UserRole.USER,
                true
        );
    }


    /**
     * Creates an authenticated Spring Security Authentication object.
     */
    private Authentication createAuthentication(
            StoreAppUserPrincipal principal
    ) {

        return new UsernamePasswordAuthenticationToken(
                principal,
                null,
                principal.getAuthorities()
        );
    }


    /**
     * Creates the authorization context Spring Security supplies
     * after matching /topic/uploads/{uploadId}.
     */
    private MessageAuthorizationContext<?> createContext(String uploadId) {

        Message<byte[]> message =
                MessageBuilder.withPayload(new byte[0]).build();

        Map<String, String> variables =
                uploadId == null
                        ? Map.of()
                        : Map.of("uploadId", uploadId);

        return new MessageAuthorizationContext<>(message, variables);
    }


    @Test
    void shouldAllowUserToSubscribeToOwnUpload() {

        StoreAppUserPrincipal principal = createPrincipal(userAId);

        // Simulate successful ownership verification.
        when(uploadSessionService.getOwnedUploadSession(
                uploadId,
                userAId
        )).thenReturn(mock(UploadSession.class));

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> createAuthentication(principal),
                createContext(uploadId.toString())
        );

        assertTrue(decision.isGranted());

        // Verify that ownership was checked using the authenticated user's ID.
        verify(uploadSessionService).getOwnedUploadSession(
                uploadId,
                userAId
        );
    }


    @Test
    void shouldDenyUserWhenUploadBelongsToSomeoneElse() {

        StoreAppUserPrincipal principal = createPrincipal(userAId);

        // The service returns not-found when the authenticated user
        // does not own the requested upload.
        when(uploadSessionService.getOwnedUploadSession(
                uploadId,
                userAId
        )).thenThrow(new UploadSessionNotFoundException(uploadId));

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> createAuthentication(principal),
                createContext(uploadId.toString())
        );

        assertFalse(decision.isGranted());
    }


    @Test
    void shouldDenyUnauthenticatedUser() {

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> null,
                createContext(uploadId.toString())
        );

        assertFalse(decision.isGranted());

        // An unauthenticated request should not query upload ownership.
        verifyNoInteractions(uploadSessionService);
    }


    @Test
    void shouldDenyAuthenticationWithUnexpectedPrincipal() {

        // This is authenticated, but it is not a StoreAppUserPrincipal.
        Authentication authentication =
                new UsernamePasswordAuthenticationToken(
                        "unexpected-user",
                        null,
                        List.of()
                );

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> authentication,
                createContext(uploadId.toString())
        );

        assertFalse(decision.isGranted());
        verifyNoInteractions(uploadSessionService);
    }


    @Test
    void shouldDenyInvalidUploadId() {

        StoreAppUserPrincipal principal = createPrincipal(userAId);

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> createAuthentication(principal),
                createContext("this-is-not-a-uuid")
        );

        assertFalse(decision.isGranted());
        verifyNoInteractions(uploadSessionService);
    }


    @Test
    void shouldDenyMissingUploadId() {

        StoreAppUserPrincipal principal = createPrincipal(userAId);

        AuthorizationDecision decision = authorizationManager.authorize(
                () -> createAuthentication(principal),
                createContext(null)
        );

        assertFalse(decision.isGranted());
        verifyNoInteractions(uploadSessionService);
    }
}