package com.stranger.application.ai.worker;

import com.stranger.application.ai.client.VlmClient;
import com.stranger.application.ai.client.VlmClientException;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.dto.response.VlmInferenceResponse;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;

import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.io.IOException;

import java.time.Instant;

import java.util.Optional;
import java.util.UUID;


/**
 * Background worker responsible for VLM image-analysis jobs.
 *
 * PROCESSING FLOW:
 *
 * 1. Find an available IMAGE_ANALYSIS job.
 * 2. Atomically claim the job in PostgreSQL.
 * 3. Retrieve the user's stored image through ObjectService.
 * 4. Read the image into memory.
 * 5. Send the image and prompt to the FastAPI VLM service.
 * 6. Save the generated answer in the AI job.
 * 7. Notify clients through the existing AI job event system.
 *
 * The worker does not implement its own queue or job lifecycle.
 * It reuses StoreApp's existing AI infrastructure.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        prefix = "storeapp.ai.vlm.worker",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class VlmImageAnalysisWorker {


    // ============================================================
    // CONFIGURATION
    // ============================================================

    // FastAPI currently accepts images up to 10 MB.
    private static final int MAX_IMAGE_SIZE_BYTES =
            10 * 1024 * 1024;

    // Default generation settings.
    private static final int DEFAULT_MAX_TOKENS = 100;

    private static final double DEFAULT_TEMPERATURE = 0.8;

    private static final double DEFAULT_TOP_P = 0.9;

    private static final String DEFAULT_PROMPT =
            "Describe this image.";


    // ============================================================
    // DEPENDENCIES
    // ============================================================

    private final AiJobService aiJobService;

    private final ObjectService objectService;

    private final VlmClient vlmClient;

    private final ObjectMapper objectMapper;


    /**
     * Constructs the VLM background worker.
     */
    public VlmImageAnalysisWorker(
            AiJobService aiJobService,
            ObjectService objectService,
            VlmClient vlmClient,
            ObjectMapper objectMapper
    ) {

        this.aiJobService = aiJobService;

        this.objectService = objectService;

        this.vlmClient = vlmClient;

        this.objectMapper = objectMapper;
    }


    // ============================================================
    // 1. POLL THE AI JOB QUEUE
    // ============================================================

    /**
     * Periodically checks PostgreSQL for available image-analysis jobs.
     *
     * Each execution processes at most one job.
     *
     * The scheduled delay starts after the previous execution finishes.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.vlm.worker.poll-delay-ms:2000}",
            scheduler = "vlmTaskScheduler"
    )
    public void processNextJob() {

        try {

            /*
             * Atomically claim a job.
             *
             * The service uses PostgreSQL FOR UPDATE SKIP LOCKED
             * so another application instance cannot claim
             * the same queued job simultaneously.
             *
             * The returned job is already marked RUNNING.
             */
            Optional<AiJob> nextJob =
                    aiJobService.claimNextQueuedJob(
                            AiJobType.IMAGE_ANALYSIS
                    );

            if (nextJob.isEmpty()) {
                return;
            }

            AiJob job = nextJob.get();

            log.info(
                    "Claimed VLM image-analysis job {}.",
                    job.getId()
            );

            // Execute inference outside the database claim transaction.
            processClaimedJob(job);

        } catch (Exception exception) {

            // A queue polling failure must not stop future executions.
            log.error(
                    "Unexpected error while polling the VLM job queue.",
                    exception
            );
        }
    }


    // ============================================================
    // 2. PROCESS A CLAIMED JOB
    // ============================================================

    /**
     * Executes a previously claimed image-analysis job.
     *
     * @param job job already transitioned to RUNNING
     */
    private void processClaimedJob(AiJob job) {

        UUID jobId = job.getId();

        try {

            // ----------------------------------------------------
            // STEP 1: CHECK JOB STATUS
            // ----------------------------------------------------

            if (!isJobRunning(job)) {

                log.info(
                        "VLM job {} is no longer running.",
                        jobId
                );

                return;
            }

            aiJobService.updateProgress(
                    jobId,
                    5,
                    "Preparing image analysis."
            );


            // ----------------------------------------------------
            // STEP 2: VALIDATE INPUT OBJECT
            // ----------------------------------------------------

            UUID inputObjectId = job.getInputObjectId();

            if (inputObjectId == null) {

                throw new IllegalArgumentException(
                        "Image-analysis job does not contain an input object."
                );
            }

            /*
             * ObjectService performs the normal StoreApp checks:
             *
             * - Object must exist.
             * - Object must belong to this user.
             * - Object must be ACTIVE.
             * - Object integrity must be verified.
             *
             * This also supports distributed-object reconstruction.
             */
            ObjectDownload download = objectService.download(
                    inputObjectId,
                    job.getOwnerId()
            );

            aiJobService.updateProgress(
                    jobId,
                    20,
                    "Retrieved input image."
            );


            // ----------------------------------------------------
            // STEP 3: READ IMAGE DATA
            // ----------------------------------------------------

            Resource resource = download.resource();

            byte[] imageBytes;

            try (InputStream inputStream =
                         resource.getInputStream()) {

                /*
                 * Read at most 10 MB plus one byte.
                 *
                 * This prevents an unexpectedly large stored object
                 * from consuming unlimited worker memory.
                 */
                imageBytes = inputStream.readNBytes(
                        MAX_IMAGE_SIZE_BYTES + 1
                );
            }

            if (imageBytes.length == 0) {

                throw new IllegalArgumentException(
                        "Stored image is empty."
                );
            }

            if (imageBytes.length > MAX_IMAGE_SIZE_BYTES) {

                throw new IllegalArgumentException(
                        "Stored image exceeds the 10 MB limit."
                );
            }

            /*
             * Retrieve the original filename and MIME type
             * from the stored object's metadata.
             */
            String filename =
                    download.metadata().getOriginalFilename();

            String contentType =
                    download.metadata().getContentType();


            // ----------------------------------------------------
            // STEP 4: READ REQUEST PARAMETERS
            // ----------------------------------------------------

            ImageAnalysisParameters parameters =
                    parseParameters(job.getRequestPayload());

            aiJobService.updateProgress(
                    jobId,
                    35,
                    "Image prepared. Sending request to PaliGemma."
            );


            // ----------------------------------------------------
            // STEP 5: CHECK CANCELLATION BEFORE INFERENCE
            // ----------------------------------------------------

            if (!isJobRunning(job)) {

                log.info(
                        "VLM job {} was cancelled before inference.",
                        jobId
                );

                return;
            }


            // ----------------------------------------------------
            // STEP 6: CALL FASTAPI
            // ----------------------------------------------------

            log.info(
                    "Sending image-analysis job {} to FastAPI.",
                    jobId
            );

            /*
             * VlmClient sends:
             *
             * image
             * prompt
             * max_tokens_to_generate
             * temperature
             * top_p
             * do_sample
             *
             * to the running PaliGemma service.
             */
            VlmInferenceResponse result =
                    vlmClient.analyzeImage(
                            imageBytes,
                            filename,
                            contentType,
                            parameters.prompt(),
                            parameters.maxTokensToGenerate(),
                            parameters.temperature(),
                            parameters.topP(),
                            parameters.doSample()
                    );


            // ----------------------------------------------------
            // STEP 7: CHECK CANCELLATION AFTER INFERENCE
            // ----------------------------------------------------

            /*
             * PaliGemma inference cannot currently be interrupted
             * by this Java worker.
             *
             * If the user cancelled the job during inference,
             * do not overwrite its CANCELLED status with COMPLETED.
             */
            if (!isJobRunning(job)) {

                log.info(
                        "VLM job {} was cancelled during inference.",
                        jobId
                );

                return;
            }


            // ----------------------------------------------------
            // STEP 8: SAVE GENERATED ANSWER
            // ----------------------------------------------------

            /*
             * IMAGE_ANALYSIS produces a textual result.
             *
             * It does not create a new StoreApp object.
             *
             * The answer is stored directly in result_payload.
             */
            aiJobService.completeJob(
                    jobId,
                    null,
                    result.answer()
            );

            log.info(
                    "VLM job {} completed successfully. Generation time: {} seconds.",
                    jobId,
                    result.generationTimeSeconds()
            );

        } catch (IllegalArgumentException exception) {

            /*
             * Invalid input is permanent.
             *
             * Retrying malformed image data or invalid model
             * parameters would not fix the problem.
             */
            handleFailure(
                    job,
                    "INVALID_IMAGE_ANALYSIS_REQUEST",
                    "The image-analysis request contains invalid input.",
                    false,
                    exception
            );

        } catch (Exception exception) {

            /*
             * Network failures, unavailable FastAPI instances,
             * storage read failures and other unexpected problems
             * may be temporary.
             */
            handleFailure(
                    job,
                    "VLM_PROCESSING_FAILED",
                    "The image-analysis request could not be completed.",
                    true,
                    exception
            );
        }
    }


    // ============================================================
    // 3. CHECK WHETHER A JOB IS STILL RUNNING
    // ============================================================

    /**
     * Retrieves the latest database state of a job.
     *
     * This is important because a user may cancel a job
     * while the worker is processing its image.
     */
    private boolean isJobRunning(AiJob originalJob) {

        AiJob currentJob = aiJobService.getJob(
                originalJob.getId(),
                originalJob.getOwnerId()
        );

        return currentJob.getStatus() == AiJobStatus.RUNNING;
    }


    // ============================================================
    // 4. PARSE REQUEST PARAMETERS
    // ============================================================

    /**
     * Extracts VLM-specific settings from the stored JSON payload.
     *
     * Supports both:
     *
     * question / prompt
     * max_tokens_to_generate / maxTokensToGenerate
     * do_sample / doSample
     *
     * This allows StoreApp to use readable JSON conventions
     * while remaining compatible with FastAPI field names.
     */
    private ImageAnalysisParameters parseParameters(
            String requestPayload
    ) throws IOException {

        JsonNode root = objectMapper.readTree(
                requestPayload == null || requestPayload.isBlank()
                        ? "{}"
                        : requestPayload
        );

        if (root == null || !root.isObject()) {

            throw new IllegalArgumentException(
                    "AI job parameters must be a JSON object."
            );
        }

        String prompt = readText(
                root,
                "question",
                "prompt",
                DEFAULT_PROMPT
        );

        int maxTokens = readInteger(
                root,
                "max_tokens_to_generate",
                "maxTokensToGenerate",
                DEFAULT_MAX_TOKENS
        );

        double temperature = readDouble(
                root,
                "temperature",
                null,
                DEFAULT_TEMPERATURE
        );

        double topP = readDouble(
                root,
                "top_p",
                "topP",
                DEFAULT_TOP_P
        );

        boolean doSample = readBoolean(
                root,
                "do_sample",
                "doSample",
                false
        );

        return new ImageAnalysisParameters(
                prompt,
                maxTokens,
                temperature,
                topP,
                doSample
        );
    }


    private String readText(
            JsonNode root,
            String firstName,
            String secondName,
            String defaultValue
    ) {

        JsonNode value = findParameter(
                root,
                firstName,
                secondName
        );

        return value == null
                ? defaultValue
                : value.asString(defaultValue);
    }


    private int readInteger(
            JsonNode root,
            String firstName,
            String secondName,
            int defaultValue
    ) {

        JsonNode value = findParameter(
                root,
                firstName,
                secondName
        );

        return value == null
                ? defaultValue
                : value.asInt(defaultValue);
    }


    private double readDouble(
            JsonNode root,
            String firstName,
            String secondName,
            double defaultValue
    ) {

        JsonNode value = findParameter(
                root,
                firstName,
                secondName
        );

        return value == null
                ? defaultValue
                : value.asDouble(defaultValue);
    }


    private boolean readBoolean(
            JsonNode root,
            String firstName,
            String secondName,
            boolean defaultValue
    ) {

        JsonNode value = findParameter(
                root,
                firstName,
                secondName
        );

        return value == null
                ? defaultValue
                : value.asBoolean(defaultValue);
    }


    private JsonNode findParameter(
            JsonNode root,
            String firstName,
            String secondName
    ) {

        JsonNode value = root.get(firstName);

        if (value == null && secondName != null) {
            value = root.get(secondName);
        }

        return value;
    }


    // ============================================================
    // 5. HANDLE PROCESSING FAILURE
    // ============================================================

    /**
     * Marks a failed attempt and optionally schedules a retry.
     *
     * Retry delay increases exponentially:
     *
     * Attempt 1: 5 seconds
     * Attempt 2: 10 seconds
     * Attempt 3: 20 seconds
     * Attempt 4: 40 seconds
     * Later attempts: 60 seconds
     *
     * The maximum number of attempts comes from AiJob.
     */
    private void handleFailure(
            AiJob job,
            String errorCode,
            String safeErrorMessage,
            boolean retryable,
            Exception exception
    ) {

        UUID jobId = job.getId();

        log.error(
                "VLM processing failed for job {}.",
                jobId,
                exception
        );

        try {

            // Recheck the database before changing job state.
            AiJob currentJob = aiJobService.getJob(
                    jobId,
                    job.getOwnerId()
            );

            /*
             * Do not change jobs that were cancelled or otherwise
             * moved to a terminal state while processing.
             */
            if (currentJob.getStatus() != AiJobStatus.RUNNING) {

                log.info(
                        "Skipping failure update because job {} is no longer running.",
                        jobId
                );

                return;
            }

            // Record the current failed attempt.
            aiJobService.failJob(
                    jobId,
                    errorCode,
                    safeErrorMessage
            );

            int attemptCount = job.getAttemptCount();

            int maxAttempts = job.getMaxAttempts();

            // Retry only when the failure is retryable.
            if (retryable && attemptCount < maxAttempts) {

                long retryDelaySeconds =
                        calculateRetryDelay(attemptCount);

                Instant retryAt = Instant.now().plusSeconds(
                        retryDelaySeconds
                );

                aiJobService.scheduleRetry(
                        jobId,
                        retryAt
                );

                log.info(
                        "Scheduled retry for VLM job {} in {} seconds.",
                        jobId,
                        retryDelaySeconds
                );
            }

        } catch (Exception handlingException) {

            log.error(
                    "Failed to update failure state for VLM job {}.",
                    jobId,
                    handlingException
            );
        }
    }


    // ============================================================
    // 6. CALCULATE RETRY DELAY
    // ============================================================

    private long calculateRetryDelay(int attemptCount) {

        // Avoid large exponential shifts.
        int exponent = Math.min(
                Math.max(attemptCount - 1, 0),
                4
        );

        return Math.min(
                5L * (1L << exponent),
                60L
        );
    }


    // ============================================================
    // 7. REQUEST PARAMETER RECORD
    // ============================================================

    /**
     * Holds validated parameters for one image-analysis request.
     */
    private record ImageAnalysisParameters(

            String prompt,

            int maxTokensToGenerate,

            double temperature,

            double topP,

            boolean doSample

    ) {
    }
}