package com.stranger.application.ai.controller;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.dto.request.CreateAiJobRequest;
import com.stranger.application.ai.dto.response.AiJobResponse;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.authentication.security.StoreAppUserPrincipal;

import jakarta.validation.Valid;

import lombok.RequiredArgsConstructor;

import org.springframework.data.domain.Page;

import org.springframework.http.ResponseEntity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.UUID;


/**
 * Exposes REST endpoints for managing AI jobs.
 *
 * BASE URL:
 *
 * /api/ai/jobs
 *
 * RESPONSIBILITIES:
 *
 * 1. Receive AI job requests.
 * 2. Extract the authenticated user's identity.
 * 3. Delegate operations to AiJobService.
 * 4. Convert entities into response DTOs.
 * 5. Return appropriate HTTP responses.
 *
 * This controller does not execute AI models.
 *
 * Actual inference will happen in separate AI workers.
 */
@RestController
@RequestMapping("/api/ai/jobs")
@RequiredArgsConstructor
public class AiJobController {

    // Central business-logic service.
    private final AiJobService aiJobService;


    // ============================================================
    // 1. CREATE AI JOB
    // ============================================================

    /**
     * Creates a new AI processing job.
     *
     * POST /api/ai/jobs
     *
     * The job starts in QUEUED status.
     *
     * The authenticated user's ID is extracted from
     * StoreAppUserPrincipal, never from the request body.
     */
    @PostMapping
    public ResponseEntity<AiJobResponse> createJob(

            @Valid @RequestBody
            CreateAiJobRequest request,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        // Obtain the identity of the authenticated user.
        UUID ownerId = principal.userId();

        /*
         * Convert operation parameters into their JSON representation.
         *
         * When no parameters are provided, use an empty JSON object.
         */
        String requestPayload = request.parameters() == null
                ? "{}"
                : request.parameters().toString();

        // Delegate job creation and ownership validation to the service.
        AiJob job = aiJobService.createJob(
                ownerId,
                request.jobType(),
                request.inputObjectId(),
                requestPayload
        );

        // Construct the URL of the newly created job.
        URI location = URI.create(
                "/api/ai/jobs/" + job.getId()
        );

        // Return HTTP 201 Created.
        return ResponseEntity
                .created(location)
                .body(AiJobResponse.from(job));
    }


    // ============================================================
    // 2. GET AI JOB
    // ============================================================

    /**
     * Retrieves the current state of an AI job.
     *
     * GET /api/ai/jobs/{jobId}
     *
     * A user can retrieve only their own jobs.
     */
    @GetMapping("/{jobId}")
    public ResponseEntity<AiJobResponse> getJob(

            @PathVariable UUID jobId,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        // Extract the authenticated user's ID.
        UUID ownerId = principal.userId();

        // The service verifies job ownership.
        AiJob job = aiJobService.getJob(
                jobId,
                ownerId
        );

        return ResponseEntity.ok(
                AiJobResponse.from(job)
        );
    }


    // ============================================================
    // 3. LIST AI JOBS
    // ============================================================

    /**
     * Retrieves paginated AI job history.
     *
     * GET /api/ai/jobs?page=0&size=20
     *
     * Newest jobs appear first.
     */
    @GetMapping
    public ResponseEntity<Page<AiJobResponse>> listJobs(

            @RequestParam(defaultValue = "0")
            int page,

            @RequestParam(defaultValue = "20")
            int size,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        // Only retrieve jobs belonging to the authenticated user.
        UUID ownerId = principal.userId();

        Page<AiJob> jobs = aiJobService.listJobs(
                ownerId,
                page,
                size
        );

        // Convert every entity into its API representation.
        Page<AiJobResponse> responses =
                jobs.map(AiJobResponse::from);

        return ResponseEntity.ok(responses);
    }


    // ============================================================
    // 4. CANCEL AI JOB
    // ============================================================

    /**
     * Cancels a queued or running AI job.
     *
     * DELETE /api/ai/jobs/{jobId}
     *
     * Returns the updated job so the client knows
     * that cancellation was accepted.
     */
    @DeleteMapping("/{jobId}")
    public ResponseEntity<AiJobResponse> cancelJob(

            @PathVariable UUID jobId,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal

    ) {

        UUID ownerId = principal.userId();

        // The service verifies ownership and cancellation rules.
        AiJob cancelledJob = aiJobService.cancelJob(
                jobId,
                ownerId
        );

        return ResponseEntity.ok(
                AiJobResponse.from(cancelledJob)
        );
    }
}