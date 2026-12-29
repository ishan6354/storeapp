package com.stranger.application.tinylink.controller;
import static org.junit.jupiter.api.Assertions.assertFalse;
import java.util.concurrent.atomic.AtomicBoolean;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.InputStream;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import com.stranger.application.storage.TemporaryDirectoryLease;
import com.stranger.application.storage.DeleteOnCloseResource;
import com.stranger.application.config.DownloadResourceCleanupWebMvcConfig;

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

import static org.junit.jupiter.api.Assertions.assertTrue;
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
        DownloadResourceCleanupWebMvcConfig.class,
        com.stranger.application.web.DownloadResourceCleanupInterceptor.class,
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
    // ============================================================
    // 2. CLEANUP WHEN AN HTTP RANGE REQUEST IS UNSATISFIABLE
    // ============================================================

    @Test
    void shouldCleanDistributedDownloadWhenRangeIsUnsatisfiable()
            throws Exception {

        String shortCode = "range-cleanup";
        UUID objectId = UUID.randomUUID();

        byte[] fileContent =
                "shared distributed file".getBytes(StandardCharsets.UTF_8);

        Path temporaryDirectory =
                Files.createTempDirectory("storapp-download-");

        Path assembledFile =
                temporaryDirectory.resolve("object.bin");

        Files.write(assembledFile, fileContent);

        Path leaseFile = temporaryDirectory.resolveSibling(
                temporaryDirectory.getFileName() + ".lease"
        );

        TemporaryDirectoryLease lease =
                TemporaryDirectoryLease.acquire(temporaryDirectory);

        AtomicBoolean streamOpened = new AtomicBoolean(false);

        DeleteOnCloseResource resource = new DeleteOnCloseResource(
                assembledFile,
                temporaryDirectory,
                lease
        ) {
            @Override
            public InputStream getInputStream() throws IOException {
                streamOpened.set(true);

                // Bypass stream-close cleanup so this test specifically
                // verifies the HTTP request-completion cleanup hook.
                return Files.newInputStream(assembledFile);
            }
        };

        try {

            when(sharedLinkService.getUsableObjectId(shortCode))
                    .thenReturn(objectId);

            StoredObject metadata = mock(StoredObject.class);

            when(metadata.getContentType())
                    .thenReturn("application/octet-stream");

            when(metadata.getOriginalFilename())
                    .thenReturn("distributed-file.bin");

            when(metadata.getSizeBytes())
                    .thenReturn((long) fileContent.length);

            when(objectService.downloadShared(objectId))
                    .thenReturn(new ObjectDownload(metadata, resource));

            mockMvc.perform(
                            get("/s/{shortCode}", shortCode)
                                    .header(
                                            HttpHeaders.RANGE,
                                            "bytes=1000-2000"
                                    )
                    )
                    .andExpect(status().isRequestedRangeNotSatisfiable());

            // Spring opens the resource while processing this response.
            assertTrue(
                    streamOpened.get(),
                    "Spring should open the resource during response processing."
            );

            // The request-completion interceptor must delete the directory.
            assertFalse(
                    Files.exists(temporaryDirectory),
                    "The temporary download directory should be deleted."
            );

            assertFalse(
                    Files.exists(leaseFile),
                    "The temporary directory lease file should be deleted."
            );

            verify(objectService).downloadShared(objectId);

        } finally {

            // Ensure the test does not leave temporary files behind.
            if (Files.exists(temporaryDirectory)
                    || Files.exists(leaseFile)) {
                resource.cleanup();
            }
        }
    }


    // ============================================================
    // 3. INVALID SHARING LINK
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
    // 4. OBJECT TEMPORARILY UNAVAILABLE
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
    // 5. OTHER ENDPOINTS MUST REMAIN PROTECTED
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