package com.stranger.application.tinylink.controller;

// Stored object metadata.
import com.stranger.application.domain.StoredObject;

// Handles the actual object download.
import com.stranger.application.service.ObjectService;
import com.stranger.application.storage.DownloadResourceCleanup;
import com.stranger.application.service.records.ObjectDownload;

import com.stranger.application.tinylink.service.SharedLinkService;

import lombok.RequiredArgsConstructor;

import org.springframework.core.io.Resource;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.UUID;


/**
 * Provides public downloads through TinyLink sharing URLs.
 *
 * BASE URL:
 *
 * /s/{shortCode}
 *
 *
 * RESPONSIBILITIES:
 *
 * 1. Receive the public sharing-link request.
 * 2. Validate the short code through SharedLinkService.
 * 3. Retrieve the associated object through ObjectService.
 * 4. Construct the downloadable HTTP response.
 *
 *
 * IMPORTANT:
 *
 * This controller does not directly access PostgreSQL or storage.
 *
 * SharedLinkService handles link authorization.
 *
 * ObjectService handles object retrieval, integrity verification
 * and distributed reconstruction.
 *
 * No authenticated user is required because possession of a
 * valid sharing URL provides the intended access.
 */
@RestController
@RequestMapping("/s")
@RequiredArgsConstructor
public class PublicSharedLinkController {

    // Validates and resolves public sharing links.
    private final SharedLinkService sharedLinkService;

    // Retrieves objects using the existing StoreApp download pipeline.
    private final ObjectService objectService;


    // ============================================================
    // 1. DOWNLOAD THROUGH PUBLIC SHARING LINK
    // ============================================================

    /**
     * Downloads an object using its public sharing code.
     *
     * HTTP:
     *
     * GET /s/{shortCode}
     *
     * AUTHENTICATION:
     *
     * Not required.
     *
     * The sharing code acts as a bearer capability.
     *
     * PROCESS:
     *
     * 1. Resolve the short code.
     * 2. Reject nonexistent, expired or revoked links.
     * 3. Retrieve the associated ACTIVE object.
     * 4. Stream the object to the client.
     *
     * @param shortCode public sharing code
     * @return downloadable object
     * @throws IOException if the underlying storage operation fails
     */
    @GetMapping("/{shortCode}")
    public ResponseEntity<Resource> downloadSharedObject(

            @PathVariable String shortCode,
            HttpServletRequest request

    ) throws IOException {

        /*
         * STEP 1: VALIDATE THE SHARING LINK.
         *
         * This checks:
         *
         * - Whether the short code exists.
         * - Whether the link has been revoked.
         * - Whether the link has expired.
         */
        // Resolve the short code through Redis/PostgreSQL.
        UUID objectId = sharedLinkService.getUsableObjectId(shortCode);


        /*
         * STEP 2: RETRIEVE THE ASSOCIATED OBJECT.
         *
         * The link has already been authorized.
         *
         * ObjectService now checks that the object remains ACTIVE
         * and performs the usual storage and integrity checks.
         */
        // Download the object using its resolved ID.
        ObjectDownload download = objectService.downloadShared(objectId);

        // Clean up temporary distributed-download files after this request.
        DownloadResourceCleanup.register(request, download.resource());


        // Extract the object's metadata.
        StoredObject metadata = download.metadata();


        // Resolve the stored MIME type.
        MediaType contentType = resolveContentType(
                metadata.getContentType()
        );


        /*
         * STEP 3: BUILD THE DOWNLOAD RESPONSE.
         *
         * The file is returned as a Resource, so Spring can
         * stream it instead of requiring a byte[] containing
         * the entire file in application memory.
         */
        return ResponseEntity.ok()

                // Tell the client the type of file being downloaded.
                .contentType(contentType)

                // Include the expected file size.
                .contentLength(metadata.getSizeBytes())

                /*
                 * Attachment instructs the browser to download
                 * the file rather than treating it as a web page.
                 */
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(metadata.getOriginalFilename())
                                .build()
                                .toString()
                )

                // Prevent browsers from guessing the content type.
                .header("X-Content-Type-Options", "nosniff")

                /*
                 * Public sharing URLs may be forwarded to others.
                 *
                 * Avoid storing downloaded responses in browser
                 * or intermediary caches.
                 */
                .header(HttpHeaders.CACHE_CONTROL, "no-store")

                // Attach the Resource returned by ObjectService.
                .body(download.resource());
    }


    // ============================================================
    // PRIVATE HELPER
    // ============================================================

    /**
     * Converts a stored MIME type into Spring's MediaType.
     *
     * Invalid or missing values fall back to application/octet-stream.
     *
     * @param contentType MIME type stored in object metadata
     * @return valid Spring MediaType
     */
    private MediaType resolveContentType(String contentType) {

        if (contentType == null || contentType.isBlank()) {

            return MediaType.APPLICATION_OCTET_STREAM;
        }

        try {

            return MediaType.parseMediaType(contentType);

        } catch (InvalidMediaTypeException exception) {

            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}