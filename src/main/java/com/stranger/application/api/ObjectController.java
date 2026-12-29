package com.stranger.application.api;

// Response DTOs returned by the object-management endpoints.
import com.stranger.application.api.dto.response.ObjectAvailabilityResponse;
import com.stranger.application.api.dto.response.ObjectPageResponse;
import com.stranger.application.api.dto.response.ObjectResponse;

// Represents metadata retrieved through the Redis cache.
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.cache.ObjectMetadataCacheEntry;

// JPA entity representing a stored object.
import com.stranger.application.domain.StoredObject;

// Internal result containing the object's availability information.
import com.stranger.application.exception.ObjectDeletionPendingException;
import com.stranger.application.service.records.ObjectAvailabilityAssessment;

// Contains the downloadable resource and its associated metadata.
import com.stranger.application.service.records.ObjectDownload;

// Handles object-management business logic.
import com.stranger.application.service.ObjectService;
import com.stranger.application.storage.DownloadResourceCleanup;

import lombok.RequiredArgsConstructor;

import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;

import org.springframework.http.*;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;


/**
 * Exposes REST endpoints for creating, retrieving and deleting objects.
 *
 * BASE URL:
 *
 * /api/objects
 *
 *
 * RESPONSIBILITY
 *
 * This controller is the HTTP entry point for object-management requests.
 *
 * Its responsibilities are:
 *
 * 1. Receive HTTP requests.
 * 2. Extract request parameters and uploaded files.
 * 3. Call the appropriate ObjectService method.
 * 4. Convert internal application data into API response DTOs.
 * 5. Construct the appropriate HTTP response.
 *
 *
 * IMPORTANT:
 *
 * This controller does not implement storage, replication,
 * database or caching logic.
 *
 * Those responsibilities belong to ObjectService and its
 * supporting services.
 */
@RestController
@RequestMapping("/api/objects")
@RequiredArgsConstructor
public class ObjectController {

    /*
     * Handles the actual object-management operations.
     *
     * Lombok generates a constructor for this final field.
     * Spring uses that constructor to inject ObjectService.
     */
    private final ObjectService objectService;




    // ============================================================
    // 1. UPLOAD OBJECT
    // ============================================================

    /**
     * Uploads a new object.
     *
     * HTTP:
     * POST /api/objects
     *
     * REQUEST:
     * multipart/form-data
     *
     * REQUIRED FIELD:
     * file
     *
     * PROCESS:
     *
     * 1. Receive the uploaded file.
     * 2. Pass it to ObjectService.
     * 3. Convert the resulting StoredObject into ObjectResponse.
     * 4. Return HTTP 201 Created.
     * 5. Include the new object's URL in the Location header.
     *
     * @param file file received from the client
     * @return information about the newly created object
     * @throws IOException if the upload operation fails
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ObjectResponse> upload(
            @RequestParam("file") MultipartFile file,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) throws IOException {

        // Delegate the upload and storage operation to ObjectService.
        StoredObject object = objectService.upload(file,principal.userId()
        );


        /*
         * Convert the internal database entity into an API response.
         *
         * We return a DTO rather than exposing the JPA entity directly.
         */
        ObjectResponse response = ObjectResponse.from(object);


        /*
         * HTTP 201 indicates that a new object was successfully created.
         *
         * The Location header tells the client where the object
         * can subsequently be accessed.
         */
        return ResponseEntity
                .created(URI.create("/api/objects/" + object.getId()))
                .body(response);
    }


    // ============================================================
    // 2. DOWNLOAD OBJECT
    // ============================================================

    /**
     * Downloads an existing object.
     *
     * HTTP:
     * GET /api/objects/{objectId}
     *
     * PROCESS:
     *
     * 1. Receive the object ID from the URL.
     * 2. Ask ObjectService to retrieve the object.
     * 3. Extract its metadata and downloadable Resource.
     * 4. Construct the HTTP response headers.
     * 5. Return the downloadable resource.
     *
     * Resource allows Spring to stream the file to the client
     * without requiring this controller to load the entire
     * file into a byte array.
     *
     * @param objectId unique identifier of the requested object
     * @return downloadable object
     * @throws IOException if the download operation fails
     */
    @GetMapping("/{objectId}")
    public ResponseEntity<Resource> download(
            @PathVariable UUID objectId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal,
            HttpServletRequest request
    ) throws IOException {

        /*
         * Retrieve the object through ObjectService.
         *
         * ObjectService handles the actual storage-mode-specific
         * download process.
         */
        ObjectDownload download = objectService.download(
                objectId,
                principal.userId()
        );

        // Register temporary distributed-download cleanup.
        DownloadResourceCleanup.register(request, download.resource());


        // Extract the object's metadata separately from its file contents.
        StoredObject metadata = download.metadata();


        /*
         * Convert the stored MIME type into Spring's MediaType.
         *
         * Invalid or missing content-type information falls back
         * to application/octet-stream.
         */
        MediaType contentType = resolveContentType(
                metadata.getContentType()
        );


        /*
         * Construct the HTTP download response.
         *
         * Each header tells the client how to interpret the file.
         */
        return ResponseEntity.ok()

                // Tell the client what type of file is being returned.
                .contentType(contentType)

                // Provide the expected file size in bytes.
                .contentLength(metadata.getSizeBytes())

                /*
                 * Content-Disposition: attachment instructs the browser
                 * to handle the response as a downloadable file.
                 *
                 * Preserve the original filename.
                 */
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(metadata.getOriginalFilename())
                                .build()
                                .toString()
                )

                /*
                 * Prevent browsers from guessing the content type
                 * independently of the server's Content-Type header.
                 */
                .header("X-Content-Type-Options", "nosniff")

                // Attach the Resource returned by ObjectService.
                .body(download.resource());
    }


    // ============================================================
    // 3. RETRIEVE OBJECT METADATA
    // ============================================================

    /**
     * Retrieves metadata for an existing object without downloading it.
     *
     * HTTP:
     * GET /api/objects/{objectId}/metadata
     *
     * This endpoint retrieves metadata through ObjectService's
     * cache-aware lookup.
     *
     * It does not retrieve the object's actual file contents.
     *
     * @param objectId unique identifier of the requested object
     * @return object metadata in API response format
     */
    @GetMapping("/{objectId}/metadata")
    public ResponseEntity<ObjectResponse> getObjectMetadata(
            @PathVariable UUID objectId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ){

        /*
         * Retrieve metadata through the Redis-backed cache.
         *
         * ObjectService handles cache lookup and database fallback.
         */
        ObjectMetadataCacheEntry metadata =
                objectService.getCachedMetadata(
                        objectId,
                        principal.userId()
                );


        // Convert the cache entry into the standard API response.
        return ResponseEntity.ok(
                ObjectResponse.from(metadata)
        );
    }


    // ============================================================
    // 4. DELETE OBJECT
    // ============================================================

    /**
     * Deletes an existing object.
     *
     * HTTP:
     * DELETE /api/objects/{objectId}
     *
     * ObjectService coordinates the deletion process.
     *
     * Depending on the storage mode, this can involve:
     *
     * - Acquiring a deletion lease.
     * - Removing physical data.
     * - Removing associated database metadata.
     * - Releasing deletion ownership.
     *
     * The controller does not implement these operations itself.
     *
     * HTTP 204 means the operation completed successfully
     * and there is no response body.
     *
     * @param objectId unique identifier of the object to delete
     * @return HTTP 204 No Content
     * @throws IOException if the deletion operation fails
     */
    @DeleteMapping("/{objectId}")
    public ResponseEntity<Void> delete(
            @PathVariable UUID objectId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) throws IOException {

        try {

            // Attempt the normal deletion workflow.
            objectService.delete(objectId, principal.userId());

            // Physical deletion completed on every required node.
            return ResponseEntity.noContent().build();

        } catch (ObjectDeletionPendingException exception) {

            /*
             * Physical deletion is incomplete, but the object is
             * safely retained in DELETING state for background recovery.
             */
            return ResponseEntity
                    .status(HttpStatus.ACCEPTED)
                    .build();
        }
    }


    // ============================================================
    // 5. RETRIEVE OBJECT AVAILABILITY
    // ============================================================

    /**
     * Retrieves the current availability assessment of an object.
     *
     * HTTP:
     * GET /api/objects/{objectId}/availability
     *
     * The availability assessment describes whether the object's
     * chunks can currently be retrieved from available replicas.
     *
     * ObjectService delegates the actual assessment to the
     * availability-related services.
     *
     * @param objectId unique identifier of the object
     * @return object availability information
     */
    @GetMapping("/{objectId}/availability")
    public ResponseEntity<ObjectAvailabilityResponse> getObjectAvailability(
            @PathVariable UUID objectId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) {

        // Ask ObjectService to calculate the object's availability.
        ObjectAvailabilityAssessment assessment =
                objectService.getAvailability(
                        objectId,
                        principal.userId()
                );


        // Convert the internal assessment into an API response DTO.
        return ResponseEntity.ok(
                ObjectAvailabilityResponse.from(assessment)
        );
    }


    // ============================================================
    // 6. LIST OBJECTS
    // ============================================================

    /**
     * Retrieves a paginated list of active objects.
     *
     * HTTP:
     * GET /api/objects?page=0&size=20
     *
     * QUERY PARAMETERS:
     *
     * page:
     * Zero-based page number. Default: 0.
     *
     * size:
     * Maximum number of objects returned in one page.
     * Default: 20.
     *
     * Pagination avoids returning the entire object collection
     * in a single response.
     *
     * @param page zero-based page number
     * @param size maximum number of results per page
     * @return paginated object information
     */
    @GetMapping
    public ResponseEntity<ObjectPageResponse> listObjects(

            @RequestParam(defaultValue = "0") int page,

            @RequestParam(defaultValue = "20") int size,

            @AuthenticationPrincipal StoreAppUserPrincipal principal

    ) {

        /*
         * Ask ObjectService for the requested page.
         *
         * The service handles the database query and pagination.
         */
        Page<StoredObject> objects =
                objectService.listActiveObjects(
                        principal.userId(),
                        page,
                        size
                );


        // Convert Spring's Page into the API response DTO.
        return ResponseEntity.ok(
                ObjectPageResponse.from(objects)
        );
    }


    // ============================================================
    // PRIVATE HELPER
    // ============================================================

    /**
     * Converts a MIME type String into Spring's MediaType.
     *
     * EXAMPLE:
     *
     * "application/pdf"
     *
     * becomes:
     *
     * MediaType.APPLICATION_PDF
     *
     *
     * FALLBACK:
     *
     * When content-type metadata is missing or invalid,
     * use application/octet-stream.
     *
     * This is a generic binary content type that allows the
     * download to proceed without relying on invalid metadata.
     *
     * This method is private because it is an implementation
     * detail used only by this controller.
     *
     * @param contentType MIME type stored in object metadata
     * @return a valid Spring MediaType
     */
    private MediaType resolveContentType(String contentType) {

        // Missing content-type information requires a generic fallback.
        if (contentType == null || contentType.isBlank()) {

            return MediaType.APPLICATION_OCTET_STREAM;
        }


        try {

            // Parse the stored MIME type.
            return MediaType.parseMediaType(contentType);

        } catch (InvalidMediaTypeException exception) {

            /*
             * Invalid MIME metadata should not prevent an otherwise
             * valid object from being downloaded.
             */
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}