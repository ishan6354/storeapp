package com.stranger.application.tinylink.controller;

import com.stranger.application.api.GlobalExceptionHandler;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.SharedLinkNotFoundException;
import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;
import com.stranger.application.tinylink.service.SharedLinkService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


/**
 * Tests public shared-link download controller behaviour.
 *
 * SharedLinkService resolves the short code into an object ID.
 * ObjectService retrieves the associated object.
 *
 * These tests cover:
 *
 * 1. Successful public downloads.
 * 2. Content-type fallback behaviour.
 * 3. HTTP 404 handling for unavailable sharing links.
 *
 * The dependencies are mocked because these tests focus on
 * controller behaviour and HTTP exception handling.
 */
@ExtendWith(MockitoExtension.class)
class PublicSharedLinkControllerTest {

    @Mock
    private SharedLinkService sharedLinkService;

    @Mock
    private ObjectService objectService;

    @Mock
    private StoredObject storedObject;

    @Mock
    private Resource resource;

    private PublicSharedLinkController controller;

    private MockMvc mockMvc;

    private UUID objectId;


    @BeforeEach
    void setUp() {

        // Construct the controller with its mocked dependencies.
        controller = new PublicSharedLinkController(
                sharedLinkService,
                objectService
        );

        objectId = UUID.randomUUID();

        /*
         * Build a lightweight Spring MVC environment.
         *
         * MockMvc processes the actual HTTP mapping and invokes
         * the registered GlobalExceptionHandler when an exception
         * is thrown by the controller.
         */
        mockMvc = MockMvcBuilders
                .standaloneSetup(controller)

                // Register StoreApp's actual global exception handler.
                .setControllerAdvice(new GlobalExceptionHandler())

                .build();
    }


    // ============================================================
    // 1. SUCCESSFUL PUBLIC DOWNLOAD
    // ============================================================

    @Test
    void shouldReturnObjectWhenSharingLinkIsValid() throws Exception {

        String shortCode = "abc123";

        // Resolve the short code into its associated object ID.
        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenReturn(objectId);

        // Configure the object's metadata.
        when(storedObject.getContentType())
                .thenReturn("video/mp4");

        when(storedObject.getOriginalFilename())
                .thenReturn("test-video.mp4");

        when(storedObject.getSizeBytes())
                .thenReturn(1024L);

        // Configure the download result.
        ObjectDownload download = new ObjectDownload(
                storedObject,
                resource
        );

        when(objectService.downloadShared(objectId))
                .thenReturn(download);

        // Execute the controller method directly.
        ResponseEntity<Resource> response =
                controller.downloadSharedObject(shortCode, new MockHttpServletRequest());

        // Verify the HTTP response.
        assertEquals(200, response.getStatusCode().value());

        assertEquals(
                MediaType.parseMediaType("video/mp4"),
                response.getHeaders().getContentType()
        );

        assertEquals(
                1024L,
                response.getHeaders().getContentLength()
        );

        assertEquals(
                "no-store",
                response.getHeaders().getCacheControl()
        );

        assertEquals(
                "nosniff",
                response.getHeaders().getFirst("X-Content-Type-Options")
        );

        assertNotNull(
                response.getHeaders().getFirst(
                        HttpHeaders.CONTENT_DISPOSITION
                )
        );

        assertSame(resource, response.getBody());

        // Verify the short code was resolved.
        verify(sharedLinkService).getUsableObjectId(shortCode);

        // Verify the resolved object ID reached ObjectService.
        verify(objectService).downloadShared(objectId);
    }


    // ============================================================
    // 2. MISSING CONTENT TYPE
    // ============================================================

    @Test
    void shouldUseDefaultContentTypeWhenContentTypeIsMissing()
            throws Exception {

        String shortCode = "abc123";

        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenReturn(objectId);

        when(storedObject.getContentType())
                .thenReturn(null);

        when(storedObject.getOriginalFilename())
                .thenReturn("unknown-file");

        when(storedObject.getSizeBytes())
                .thenReturn(100L);

        when(objectService.downloadShared(objectId))
                .thenReturn(new ObjectDownload(storedObject, resource));

        ResponseEntity<Resource> response =
                controller.downloadSharedObject(shortCode, new MockHttpServletRequest());

        assertEquals(
                MediaType.APPLICATION_OCTET_STREAM,
                response.getHeaders().getContentType()
        );
    }


    // ============================================================
    // 3. BLANK CONTENT TYPE
    // ============================================================

    @Test
    void shouldUseDefaultContentTypeWhenContentTypeIsBlank()
            throws Exception {

        String shortCode = "abc123";

        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenReturn(objectId);

        when(storedObject.getContentType())
                .thenReturn("   ");

        when(storedObject.getOriginalFilename())
                .thenReturn("unknown-file");

        when(storedObject.getSizeBytes())
                .thenReturn(100L);

        when(objectService.downloadShared(objectId))
                .thenReturn(new ObjectDownload(storedObject, resource));

        ResponseEntity<Resource> response =
                controller.downloadSharedObject(shortCode, new MockHttpServletRequest());

        assertEquals(
                MediaType.APPLICATION_OCTET_STREAM,
                response.getHeaders().getContentType()
        );
    }


    // ============================================================
    // 4. INVALID CONTENT TYPE
    // ============================================================

    @Test
    void shouldUseDefaultContentTypeWhenContentTypeIsInvalid()
            throws Exception {

        String shortCode = "abc123";

        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenReturn(objectId);

        when(storedObject.getContentType())
                .thenReturn("not a valid media type");

        when(storedObject.getOriginalFilename())
                .thenReturn("unknown-file");

        when(storedObject.getSizeBytes())
                .thenReturn(100L);

        when(objectService.downloadShared(objectId))
                .thenReturn(new ObjectDownload(storedObject, resource));

        ResponseEntity<Resource> response =
                controller.downloadSharedObject(shortCode, new MockHttpServletRequest());

        assertEquals(
                MediaType.APPLICATION_OCTET_STREAM,
                response.getHeaders().getContentType()
        );
    }


    // ============================================================
    // 5. UNKNOWN SHORT CODE — HTTP 404
    // ============================================================

    @Test
    void shouldReturn404WhenShortCodeDoesNotExistThroughHttp()
            throws Exception {

        String shortCode = "missing123";

        /*
         * Simulate SharedLinkService rejecting an unknown short code.
         * The real service throws this exception when no usable link
         * can be found.
         */
        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenThrow(new SharedLinkNotFoundException());

        // Send an HTTP GET request through Spring MVC.
        mockMvc.perform(
                        get("/s/{shortCode}", shortCode)
                )

                // GlobalExceptionHandler must translate it to HTTP 404.
                .andExpect(status().isNotFound());

        // Verify that the sharing-link service was called.
        verify(sharedLinkService).getUsableObjectId(shortCode);

        // An unavailable link must never reach the download service.
        verifyNoInteractions(objectService);
    }


    // ============================================================
    // 6. REVOKED SHARING LINK — HTTP 404
    // ============================================================

    @Test
    void shouldReturn404WhenSharingLinkIsRevokedThroughHttp()
            throws Exception {

        String shortCode = "revoked123";

        /*
         * SharedLinkService uses the same exception for revoked,
         * expired and nonexistent sharing links.
         *
         * This test verifies that the public HTTP endpoint returns
         * the correct response when the service rejects a revoked link.
         */
        when(sharedLinkService.getUsableObjectId(shortCode))
                .thenThrow(new SharedLinkNotFoundException());

        // Send an HTTP GET request through Spring MVC.
        mockMvc.perform(
                        get("/s/{shortCode}", shortCode)
                )

                // Revoked links must also return HTTP 404.
                .andExpect(status().isNotFound());

        verify(sharedLinkService).getUsableObjectId(shortCode);

        // The object must not be downloaded through a revoked link.
        verifyNoInteractions(objectService);
    }
}