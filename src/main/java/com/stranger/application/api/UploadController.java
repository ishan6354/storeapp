package com.stranger.application.api;

import com.stranger.application.api.dto.request.InitializeUploadRequest;
import com.stranger.application.api.dto.response.ObjectResponse;
import com.stranger.application.api.dto.response.UploadPartResponse;
import com.stranger.application.api.dto.response.UploadSessionResponse;
import com.stranger.application.api.dto.response.UploadStatusResponse;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.service.*;
import com.stranger.application.service.records.UploadCompletionResult;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/uploads")
@RequiredArgsConstructor
public class UploadController {

    private final UploadSessionService sessionService;
    private final UploadPartService partService;
    private final UploadCompletionService completionService;
    private final UploadAbortService abortService;
    private final UploadStatusService uploadStatusService;


    // Initialize a new multipart upload session.
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<UploadSessionResponse> initializeUpload(
            @RequestBody InitializeUploadRequest request
    ) {

        // Create the object metadata and upload session.
        UploadSession session = sessionService.initializeUpload(
                request.originalFilename(),
                request.contentType(),
                request.totalSizeBytes()
        );

        // A newly initialized session has no uploaded parts.
        UploadSessionResponse response = UploadSessionResponse.from(
                session,
                List.of()
        );

        // Return the session location so the client can retrieve its status.
        return ResponseEntity
                .created(URI.create("/api/uploads/" + session.getId()))
                .body(response);
    }


    // Receive and store an individual uploaded chunk.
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
            ) String expectedChecksum

    ) throws IOException {

        // Delegate chunk validation and storage to UploadPartService.
        UploadPart part = partService.uploadPart(
                uploadId,
                partNumber,
                file,
                expectedChecksum
        );

        // Convert the persisted part into an API response.
        UploadPartResponse response = UploadPartResponse.from(part);

        return ResponseEntity.ok(response);
    }


    // Retrieve the current status of an upload session.
    @GetMapping("/{uploadId}")
    public ResponseEntity<UploadSessionResponse> getUploadStatus(
            @PathVariable UUID uploadId
    ) {

        // Retrieve the upload session.
        UploadSession session = sessionService.getUploadSession(uploadId);

        // Retrieve all successfully recorded part numbers.
        List<Integer> uploadedPartNumbers =
                sessionService.getUploadedPartNumbers(uploadId);

        // Build the response containing session and progress information.
        UploadSessionResponse response = UploadSessionResponse.from(
                session,
                uploadedPartNumbers
        );

        return ResponseEntity.ok(response);
    }
    @PostMapping("/{uploadId}/complete")
    public ResponseEntity<ObjectResponse> completeUpload(
            @PathVariable UUID uploadId
    ) throws IOException {

        // Complete the upload or retrieve its previously completed object.
        UploadCompletionResult result =
                completionService.complete(uploadId);

        // Convert the stored object into the API response.
        ObjectResponse response = ObjectResponse.from(result.object());

        // Construct the canonical location of the completed object.
        URI location = URI.create(
                "/api/objects/" + result.object().getId()
        );

        // Return 201 for a new completion and 200 for an idempotent retry.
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
    @DeleteMapping("/{uploadId}")
    public ResponseEntity<Void> abortUpload(
            @PathVariable UUID uploadId
    ) throws IOException {

        // Abort the session and remove its temporary chunks.
        abortService.abort(uploadId);

        return ResponseEntity.noContent().build();
    }
    // Retrieve detailed upload and distributed-storage progress.
    @GetMapping("/{uploadId}/status")
    public ResponseEntity<UploadStatusResponse> getUploadProgressStatus(
            @PathVariable UUID uploadId
    ) {
        UploadStatusResponse response =
                uploadStatusService.getStatus(uploadId);

        return ResponseEntity.ok(response);
    }
}
