package com.stranger.application.api;

// Request DTO: contains the information needed to initialize an upload.
import com.stranger.application.api.dto.request.InitializeUploadRequest;

// Response DTOs: define the information returned to API clients.
import com.stranger.application.api.dto.response.ObjectResponse;
import com.stranger.application.api.dto.response.UploadPartResponse;
import com.stranger.application.api.dto.response.UploadSessionResponse;
import com.stranger.application.api.dto.response.UploadStatusResponse;

// Domain objects returned by our services.
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;

// Services responsible for the actual upload operations.
import com.stranger.application.service.UploadAbortService;
import com.stranger.application.service.UploadCompletionService;
import com.stranger.application.service.UploadPartService;
import com.stranger.application.service.UploadSessionService;
import com.stranger.application.service.UploadStatusService;

// Contains the result of completing an upload.
import com.stranger.application.service.records.UploadCompletionResult;

import lombok.RequiredArgsConstructor;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;


/**
 * Handles HTTP requests related to distributed file uploads.
 *
 * A client uses this controller to:
 *
 * 1. Initialize an upload session.
 * 2. Upload individual file parts.
 * 3. Check upload progress.
 * 4. Complete the upload.
 * 5. Abort an unfinished upload.
 *
 * Important:
 * This controller does not perform the actual storage operations.
 *
 * It delegates those operations to dedicated services.
 * Keeping HTTP handling separate from business logic makes
 * the application easier to understand, maintain and test.
 */
@RestController
@RequestMapping("/api/uploads")
@RequiredArgsConstructor
public class UploadController {

    /*
     * Handles creation and retrieval of upload sessions.
     */
    private final UploadSessionService sessionService;

    /*
     * Handles receiving and storing individual uploaded parts.
     */
    private final UploadPartService partService;

    /*
     * Combines uploaded parts and creates the completed distributed object.
     */
    private final UploadCompletionService completionService;

    /*
     * Handles cancellation of unfinished uploads.
     */
    private final UploadAbortService abortService;

    /*
     * Provides detailed upload and distribution progress.
     */
    private final UploadStatusService uploadStatusService;


    /**
     * Creates a new multipart upload session.
     *
     * The client sends the original filename, content type
     * and total file size.
     *
     * StoreApp creates the upload session and calculates
     * how many parts will be required.
     *
     * HTTP endpoint:
     * POST /api/uploads
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<UploadSessionResponse> initializeUpload(
            @RequestBody InitializeUploadRequest request,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) {

        // Create the object metadata and initialize its upload session.
        UploadSession session = sessionService.initializeUpload(
                request.originalFilename(),
                request.contentType(),
                request.totalSizeBytes(),
                principal.userId()
        );

        // A newly created session does not contain any uploaded parts.
        UploadSessionResponse response = UploadSessionResponse.from(
                session,
                List.of()
        );

        // Return HTTP 201 and provide the URL for retrieving session status.
        URI location = URI.create("/api/uploads/" + session.getId());

        return ResponseEntity
                .created(location)
                .body(response);
    }


    /**
     * Uploads one part of a file.
     *
     * The client sends the part using multipart/form-data.
     * The part number identifies its position in the original file.
     *
     * StoreApp delegates validation, checksum verification
     * and temporary storage to UploadPartService.
     *
     * HTTP endpoint:
     * PUT /api/uploads/{uploadId}/parts/{partNumber}
     */
    @PutMapping(
            value = "/{uploadId}/parts/{partNumber}",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE
    )
    public ResponseEntity<UploadPartResponse> uploadPart(
            @PathVariable UUID uploadId,
            @PathVariable int partNumber,
            @RequestParam("file") MultipartFile file,
            @RequestHeader(
                    value = "X-Checksum-SHA256",
                    required = false
            ) String expectedChecksum,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) throws IOException {

        // Let the service validate and store the uploaded part.
        UploadPart part = partService.uploadPart(
                uploadId,
                partNumber,
                file,
                expectedChecksum,
                principal.userId()
        );

        // Convert the stored part into the response returned to the client.
        UploadPartResponse response = UploadPartResponse.from(part);

        return ResponseEntity.ok(response);
    }


    /**
     * Retrieves the current state of an upload session.
     *
     * The response includes the session information and
     * the part numbers that have already been uploaded.
     *
     * HTTP endpoint:
     * GET /api/uploads/{uploadId}
     */
    @GetMapping("/{uploadId}")
    public ResponseEntity<UploadSessionResponse> getUploadStatus(
            @PathVariable UUID uploadId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) {

        // Retrieve the upload session.
        UploadSession session =
                sessionService.getOwnedUploadSession(
                        uploadId,
                        principal.userId()
                );

        // Retrieve the part numbers successfully uploaded so far.
        List<Integer> uploadedPartNumbers =
                sessionService.getUploadedPartNumbers(
                        uploadId,
                        principal.userId()
                );

        // Combine session information and upload progress into one response.
        UploadSessionResponse response = UploadSessionResponse.from(
                session,
                uploadedPartNumbers
        );

        return ResponseEntity.ok(response);
    }


    /**
     * Completes an upload after all required parts have been received.
     *
     * The completion service performs the actual completion workflow.
     *
     * It also handles idempotent retries:
     * repeating a completed request does not create another object.
     *
     * HTTP endpoint:
     * POST /api/uploads/{uploadId}/complete
     */
    @PostMapping("/{uploadId}/complete")
    public ResponseEntity<ObjectResponse> completeUpload(
            @PathVariable UUID uploadId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) throws IOException {

        // Complete the upload or retrieve its previously completed object.
        UploadCompletionResult result =
                completionService.complete(
                        uploadId,
                        principal.userId()
                );

        // Convert the completed object into its API response.
        ObjectResponse response = ObjectResponse.from(result.object());

        // Construct the URL through which the completed object can be accessed.
        URI location = URI.create(
                "/api/objects/" + result.object().getId()
        );

        /*
         * HTTP 201 means a new object was created.
         *
         * HTTP 200 means this was a retry of an upload
         * that had already been completed.
         */
        if (result.newlyCompleted()) {
            return ResponseEntity
                    .created(location)
                    .body(response);
        }

        return ResponseEntity
                .ok()
                .location(location)
                .body(response);
    }


    /**
     * Aborts an unfinished upload.
     *
     * The abort service handles session cancellation
     * and cleanup of temporary uploaded parts.
     *
     * HTTP endpoint:
     * DELETE /api/uploads/{uploadId}
     */
    @DeleteMapping("/{uploadId}")
    public ResponseEntity<Void> abortUpload(
            @PathVariable UUID uploadId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) throws IOException {

        // Delegate cancellation and temporary-file cleanup to the service.
        abortService.abort(uploadId, principal.userId());

        // HTTP 204 indicates successful deletion with no response body.
        return ResponseEntity.noContent().build();
    }


    /**
     * Retrieves detailed upload and distributed-storage progress.
     *
     * Unlike the basic session-status endpoint, this endpoint
     * returns the detailed progress maintained by UploadStatusService.
     *
     * HTTP endpoint:
     * GET /api/uploads/{uploadId}/status
     */
    @GetMapping("/{uploadId}/status")
    public ResponseEntity<UploadStatusResponse> getUploadProgressStatus(
            @PathVariable UUID uploadId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) {

        // Ask the status service to construct the latest progress information.
        UploadStatusResponse response =
                uploadStatusService.getStatus(
                        uploadId,
                        principal.userId()
                );

        return ResponseEntity.ok(response);
    }
}