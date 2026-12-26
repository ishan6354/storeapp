package com.stranger.application.tinylink.controller;

import com.stranger.application.api.GlobalExceptionHandler;
import com.stranger.application.authentication.security.SecurityConfig;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.ObjectUnavailableException;
import com.stranger.application.exception.SharedLinkNotFoundException;
import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;
import com.stranger.application.tinylink.service.SharedLinkService;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

import org.springframework.http.MediaType;

import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import org.springframework.web.cors.CorsConfigurationSource;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.mockito.Mockito.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;


/**
 * Tests the actual HTTP behavior of public TinyLink downloads.
 *
 * Unlike PublicSharedLinkControllerTest, which directly invokes
 * the controller method, this class sends HTTP requests through
 * Spring MVC and the Spring Security filter chain.
 *
 * This verifies:
 *
 * 1. The GET /s/{shortCode} route works.
 * 2. Public downloads do not require authentication.
 * 3. Invalid sharing links return HTTP 404.
 * 4. Unavailable objects return HTTP 503.
 * 5. Other protected endpoints still require authentication.
 */
@WebMvcTest(PublicSharedLinkController.class)
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        PublicSharedLinkHttpTest.TestSecurityConfiguration.class
})
class PublicSharedLinkHttpTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private SharedLinkService sharedLinkService;

    @MockitoBean
    private ObjectService objectService;


    // ============================================================
    // TEST SECURITY DEPENDENCIES
    // ============================================================

    /**
     * SecurityConfig normally receives these dependencies from
     * the application's real configuration.
     *
     * This is an isolated MVC test, so we provide lightweight
     * implementations instead of starting Redis-backed sessions.
     *
     * The actual SecurityConfig authorization rules are still used.
     */
    @TestConfiguration
    static class TestSecurityConfiguration {

        @Bean
        SecurityContextRepository securityContextRepository() {

            return new HttpSessionSecurityContextRepository();
        }

        @Bean
        CsrfTokenRepository csrfTokenRepository() {

            return new HttpSessionCsrfTokenRepository();
        }

        @Bean
        CorsConfigurationSource corsConfigurationSource() {

            // No special CORS configuration is needed for these tests.
            return request -> null;
        }
    }


    // ============================================================
    // 1. PUBLIC DOWNLOAD WITHOUT AUTHENTICATION
    // ============================================================

    @Test
    void shouldAllowUnauthenticatedPublicDownload() throws Exception {

        String shortCode = "abc123";

        UUID objectId = UUID.randomUUID();

        String fileContent = "shared file content";

        // Create a Resource containing sample file content.
        Resource resource = new ByteArrayResource(
                fileContent.getBytes(StandardCharsets.UTF_8)
        );

        /*
         * Resolve the short code directly into its object ID.
         *
         * The updated SharedLinkService returns UUID rather than
         * returning the complete SharedLink entity.
         */
        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenReturn(objectId);


        // Mock the stored object's metadata.
        StoredObject metadata = mock(StoredObject.class);

        when(metadata.getContentType())
                .thenReturn("video/mp4");

        when(metadata.getOriginalFilename())
                .thenReturn("test-video.mp4");

        when(metadata.getSizeBytes())
                .thenReturn((long) fileContent.length());


        // Configure the download result.
        when(objectService.downloadShared(objectId))
                .thenReturn(new ObjectDownload(metadata, resource));


        /*
         * IMPORTANT:
         *
         * We do not provide an authenticated user here.
         *
         * If this request succeeds, it confirms that the actual
         * Spring Security configuration permits public downloads.
         */
        mockMvc.perform(
                        get("/s/{shortCode}", shortCode)
                )

                .andExpect(status().isOk())

                .andExpect(content().contentType("video/mp4"))

                .andExpect(content().string(fileContent))

                .andExpect(header().string(
                        "X-Content-Type-Options",
                        "nosniff"
                ))

                .andExpect(header().string(
                        "Cache-Control",
                        "no-store"
                ))

                .andExpect(header().string(
                        "Content-Disposition",
                        org.hamcrest.Matchers.containsString("attachment")
                ));


        // Confirm that the short code was resolved into an object ID.
        verify(sharedLinkService).getUsableObjectId(shortCode);

        // Confirm that the resolved object was downloaded.
        verify(objectService).downloadShared(objectId);
    }


    // ============================================================
    // 2. INVALID SHARING LINK
    // ============================================================

    @Test
    void shouldReturn404WhenSharingLinkDoesNotExist() throws Exception {

        String shortCode = "invalid123";

        // Simulate the exception thrown for an unusable sharing link.
        SharedLinkNotFoundException exception =
                mock(SharedLinkNotFoundException.class);

        when(exception.getMessage())
                .thenReturn("Shared link not found.");

        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenThrow(exception);


        // Send an actual HTTP request.
        mockMvc.perform(
                        get("/s/{shortCode}", shortCode)
                )

                // GlobalExceptionHandler should convert it into HTTP 404.
                .andExpect(status().isNotFound());


        // ObjectService must not run when link validation fails.
        verifyNoInteractions(objectService);
    }


    // ============================================================
    // 3. OBJECT TEMPORARILY UNAVAILABLE
    // ============================================================

    @Test
    void shouldReturn503WhenSharedObjectIsUnavailable()
            throws Exception {

        String shortCode = "abc123";

        UUID objectId = UUID.randomUUID();


        // Resolve the sharing code into its object ID.
        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenReturn(objectId);


        // Simulate an unavailable distributed object.
        ObjectUnavailableException exception =
                mock(ObjectUnavailableException.class);

        when(exception.getMessage())
                .thenReturn("Object is temporarily unavailable.");

        when(objectService.downloadShared(objectId))
                .thenThrow(exception);


        mockMvc.perform(
                        get("/s/{shortCode}", shortCode)
                )

                // GlobalExceptionHandler maps this exception to HTTP 503.
                .andExpect(status().isServiceUnavailable());


        // Confirm that the shared object was requested.
        verify(objectService).downloadShared(objectId);
    }


    // ============================================================
    // 4. OTHER ENDPOINTS MUST REMAIN PROTECTED
    // ============================================================

    @Test
    void shouldRequireAuthenticationForOtherApiEndpoints()
            throws Exception {

        /*
         * This endpoint is not public.
         *
         * SecurityConfig requires authentication for every request
         * that does not match a public authorization rule.
         *
         * The security filter should reject this request before
         * Spring MVC attempts to find a controller mapping.
         */
        mockMvc.perform(
                        get("/api/objects")
                )

                .andExpect(status().isUnauthorized())

                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ));
    }
}