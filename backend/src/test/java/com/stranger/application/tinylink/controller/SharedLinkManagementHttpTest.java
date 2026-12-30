package com.stranger.application.tinylink.controller;

import com.stranger.application.api.GlobalExceptionHandler;
import com.stranger.application.authentication.domain.UserRole;
import com.stranger.application.authentication.security.SecurityConfig;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.tinylink.domain.SharedLink;
import com.stranger.application.tinylink.service.SharedLinkService;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import org.springframework.http.MediaType;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

import org.springframework.security.web.csrf.*;

import org.springframework.test.context.bean.override.mockito.MockitoBean;

import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;


/**
 * Tests the TinyLink management HTTP endpoints.
 *
 * Unlike SharedLinkServiceTest, this class tests:
 *
 * 1. HTTP routing.
 * 2. Authentication through an actual HTTP session.
 * 3. CSRF protection.
 * 4. Controller-to-service interaction.
 * 5. HTTP status codes and JSON responses.
 *
 * The service itself is mocked because its business logic
 * is already tested separately.
 */
@WebMvcTest(controllers = {
        SharedLinkController.class,
        SharedLinkRevocationController.class
})
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        SharedLinkManagementHttpTest.TestSecurityConfiguration.class
})
class SharedLinkManagementHttpTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CsrfTokenRepository csrfTokenRepository;

    @MockitoBean
    private SharedLinkService sharedLinkService;


    // ============================================================
    // TEST DATA
    // ============================================================

    private final UUID userId = UUID.randomUUID();

    private final UUID objectId = UUID.randomUUID();

    private final UUID linkId = UUID.randomUUID();


    private final String shortCode = "abc123";


    private final Instant createdAt =
            Instant.parse("2026-12-23T00:00:00Z");


    // ============================================================
    // TEST SECURITY CONFIGURATION
    // ============================================================

    @TestConfiguration
    static class TestSecurityConfiguration {

        /**
         * Store authentication in the HTTP session.
         *
         * This allows the tests to simulate an authenticated
         * user making multiple HTTP requests.
         */
        @Bean
        SecurityContextRepository securityContextRepository() {

            return new HttpSessionSecurityContextRepository();
        }


        /**
         * Store CSRF tokens in the HTTP session.
         */
        @Bean
        CsrfTokenRepository csrfTokenRepository() {

            return new HttpSessionCsrfTokenRepository();
        }


        /**
         * Disable external CORS configuration for these tests.
         *
         * These tests focus on authentication, CSRF and
         * controller behavior rather than browser CORS.
         */
        @Bean
        org.springframework.web.cors.CorsConfigurationSource corsConfigurationSource() {

            return request -> null;
        }
    }


    // ============================================================
    // AUTHENTICATION HELPER
    // ============================================================

    /**
     * Creates an HTTP session containing an authenticated user.
     *
     * Spring Security retrieves the SecurityContext from this
     * session when processing the MockMvc request.
     */
    private MockHttpSession authenticatedSession() {

        // Create the same principal type used by the application.
        StoreAppUserPrincipal principal = new StoreAppUserPrincipal(
                userId,
                "user@example.com",
                "password-hash",
                UserRole.USER,
                true
        );


        // Create an authenticated Spring Security Authentication.
        Authentication authentication =
                new UsernamePasswordAuthenticationToken(
                        principal,
                        null,
                        principal.getAuthorities()
                );


        // Create a SecurityContext and attach the authentication.
        SecurityContext context =
                SecurityContextHolder.createEmptyContext();

        context.setAuthentication(authentication);


        // Create an HTTP session.
        MockHttpSession session = new MockHttpSession();


        // Store the SecurityContext using Spring Security's
        // standard HTTP-session attribute name.
        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                context
        );


        return session;
    }


    // ============================================================
    // CSRF HELPER
    // ============================================================

    /**
     * Adds a valid CSRF token to an existing HTTP session.
     *
     * The token is saved through the same repository used
     * by the application's Spring Security configuration.
     */
    /**
     * Adds a valid XOR-masked CSRF token to an authenticated request.
     *
     * Spring Security's default CSRF request handler expects a
     * masked token in the request header, not the raw repository token.
     */
    /**
     * Adds a valid XOR-masked CSRF token to an authenticated request.
     *
     * Spring Security's default CSRF handler expects the masked
     * representation of the token in the request header.
     */
    private RequestPostProcessor withCsrf(MockHttpSession session) {

        return request -> {

            // Create the original CSRF token.
            DefaultCsrfToken csrfToken = new DefaultCsrfToken(
                    "X-CSRF-TOKEN",
                    "_csrf",
                    UUID.randomUUID().toString()
            );

            // Attach the authenticated user's session.
            request.setSession(session);

            // Save the original token using the configured repository.
            csrfTokenRepository.saveToken(
                    csrfToken,
                    request,
                    new MockHttpServletResponse()
            );

            // Use Spring Security's XOR handler to generate a masked token.
            XorCsrfTokenRequestAttributeHandler handler =
                    new XorCsrfTokenRequestAttributeHandler();

            handler.handle(
                    request,
                    new MockHttpServletResponse(),
                    () -> csrfToken
            );

            // The handler exposes a CsrfToken implementation under "_csrf".
            CsrfToken maskedToken =
                    (CsrfToken) request.getAttribute("_csrf");

            // Send the masked token in the expected request header.
            request.addHeader(
                    csrfToken.getHeaderName(),
                    maskedToken.getToken()
            );

            return request;
        };
    }


    // ============================================================
    // 1. CREATE SHARED LINK
    // ============================================================

    @Test
    void shouldCreateSharedLink() throws Exception {

        MockHttpSession session = authenticatedSession();


        // Create a mocked SharedLink returned by the service.
        SharedLink sharedLink = mock(SharedLink.class);

        when(sharedLink.getId()).thenReturn(linkId);

        when(sharedLink.getObjectId()).thenReturn(objectId);

        when(sharedLink.getShortCode()).thenReturn(shortCode);

        when(sharedLink.getCreatedAt()).thenReturn(createdAt);

        when(sharedLink.getExpiresAt()).thenReturn(null);


        when(sharedLinkService.createLink(
                eq(objectId),
                eq(userId),
                isNull()
        )).thenReturn(sharedLink);


        mockMvc.perform(
                        post("/api/objects/{objectId}/share-links", objectId)
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                )
                .andExpect(status().isCreated())

                // Verify the Location header points to the public URL.
                .andExpect(header().string(
                        "Location",
                        "/s/" + shortCode
                ))

                // Verify the response DTO.
                .andExpect(jsonPath("$.id").value(linkId.toString()))
                .andExpect(jsonPath("$.objectId").value(objectId.toString()))
                .andExpect(jsonPath("$.shortCode").value(shortCode))
                .andExpect(jsonPath("$.shareUrl").value("/s/" + shortCode));


        // Verify that the authenticated user's ID was passed
        // to the service rather than an ID supplied by the client.
        verify(sharedLinkService).createLink(
                objectId,
                userId,
                null
        );
    }


    // ============================================================
    // 2. LIST SHARED LINKS
    // ============================================================

    @Test
    void shouldListSharedLinks() throws Exception {

        MockHttpSession session = authenticatedSession();


        SharedLink sharedLink = mock(SharedLink.class);

        when(sharedLink.getId()).thenReturn(linkId);

        when(sharedLink.getObjectId()).thenReturn(objectId);

        when(sharedLink.getShortCode()).thenReturn(shortCode);

        when(sharedLink.getCreatedAt()).thenReturn(createdAt);

        when(sharedLink.getExpiresAt()).thenReturn(null);


        when(sharedLinkService.listLinks(objectId, userId))
                .thenReturn(List.of(sharedLink));


        mockMvc.perform(
                        get("/api/objects/{objectId}/share-links", objectId)
                                .session(session)
                )
                .andExpect(status().isOk())

                // The response should be an array containing one link.
                .andExpect(jsonPath("$.length()").value(1))

                .andExpect(jsonPath("$[0].id").value(linkId.toString()))

                .andExpect(jsonPath("$[0].objectId").value(objectId.toString()))

                .andExpect(jsonPath("$[0].shortCode").value(shortCode))

                .andExpect(jsonPath("$[0].shareUrl").value("/s/" + shortCode));


        verify(sharedLinkService).listLinks(objectId, userId);
    }


    // ============================================================
    // 3. REVOKE SHARED LINK
    // ============================================================

    @Test
    void shouldRevokeSharedLink() throws Exception {

        MockHttpSession session = authenticatedSession();


        mockMvc.perform(
                        delete("/api/share-links/{linkId}", linkId)
                                .session(session)
                                .with(withCsrf(session))
                )
                .andExpect(status().isNoContent());


        // The controller must pass the authenticated user's ID
        // to the service.
        verify(sharedLinkService).revokeLink(linkId, userId);
    }


    // ============================================================
    // 4. REJECT UNAUTHENTICATED REQUEST
    // ============================================================

    @Test
    void shouldRejectUnauthenticatedRequest() throws Exception {

        mockMvc.perform(
                        get("/api/objects/{objectId}/share-links", objectId)
                )
                .andExpect(status().isUnauthorized());


        verifyNoInteractions(sharedLinkService);
    }


    // ============================================================
    // 5. REJECT POST WITHOUT CSRF TOKEN
    // ============================================================

    @Test
    void shouldRejectCreateRequestWithoutCsrfToken() throws Exception {

        MockHttpSession session = authenticatedSession();


        mockMvc.perform(
                        post("/api/objects/{objectId}/share-links", objectId)
                                .session(session)
                                .contentType(MediaType.APPLICATION_JSON)
                )
                .andExpect(status().isForbidden());


        verifyNoInteractions(sharedLinkService);
    }


    // ============================================================
    // 6. REJECT DELETE WITHOUT CSRF TOKEN
    // ============================================================

    @Test
    void shouldRejectRevokeRequestWithoutCsrfToken() throws Exception {

        MockHttpSession session = authenticatedSession();


        mockMvc.perform(
                        delete("/api/share-links/{linkId}", linkId)
                                .session(session)
                )
                .andExpect(status().isForbidden());


        verifyNoInteractions(sharedLinkService);
    }


    // ============================================================
    // 7. HIDE OBJECT OWNERSHIP FAILURE
    // ============================================================

    @Test
    void shouldReturn404WhenUserDoesNotOwnObject() throws Exception {

        MockHttpSession session = authenticatedSession();


        // Simulate the service discovering that this object
        // does not belong to the authenticated user.
        when(sharedLinkService.createLink(
                eq(objectId),
                eq(userId),
                isNull()
        )).thenThrow(new ObjectNotFoundException(objectId));


        mockMvc.perform(
                        post("/api/objects/{objectId}/share-links", objectId)
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                )
                .andExpect(status().isNotFound());


        verify(sharedLinkService).createLink(
                objectId,
                userId,
                null
        );
    }


    // ============================================================
    // 8. HIDE LINK OWNERSHIP FAILURE
    // ============================================================

    @Test
    void shouldReturn404WhenUserDoesNotOwnLink() throws Exception {

        MockHttpSession session = authenticatedSession();


        // Simulate attempting to revoke another user's link.
// Since revokeLink() returns void, use doThrow().
        doThrow(new ObjectNotFoundException(linkId))
                .when(sharedLinkService)
                .revokeLink(linkId, userId);


        mockMvc.perform(
                        delete("/api/share-links/{linkId}", linkId)
                                .session(session)
                                .with(withCsrf(session))
                )
                .andExpect(status().isNotFound());


        verify(sharedLinkService).revokeLink(linkId, userId);
    }


    // ============================================================
    // 9. REJECT INVALID EXPIRATION
    // ============================================================

    @Test
    void shouldReturn400WhenExpirationIsInvalid() throws Exception {

        MockHttpSession session = authenticatedSession();


        // The service rejects an expiration timestamp in the past.
        when(sharedLinkService.createLink(
                eq(objectId),
                eq(userId),
                any(Instant.class)
        )).thenThrow(new InvalidRequestException("Expiration must be in the future."));


        String requestBody = """
                {
                    "expiresAt": "2020-01-01T00:00:00Z"
                }
                """;


        mockMvc.perform(
                        post("/api/objects/{objectId}/share-links", objectId)
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )
                .andExpect(status().isBadRequest());


        verify(sharedLinkService).createLink(
                eq(objectId),
                eq(userId),
                any(Instant.class)
        );
    }
}