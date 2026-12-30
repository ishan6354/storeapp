package com.stranger.application.ai.worker;

import com.stranger.application.ai.client.VlmClient;
import com.stranger.application.ai.client.VlmClientException;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.dto.response.VlmInferenceResponse;
import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobLeaseLostException;
import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.ai.service.AiJobLeaseHeartbeatService.Lease;

import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;

import com.stranger.application.storage.RequestCompletionCleanup;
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

    private final AiJobLeaseHeartbeatService heartbeatService;


    /**
     * Constructs the VLM background worker.
     */
    public VlmImageAnalysisWorker(
            AiJobService aiJobService,
            ObjectService objectService,
            VlmClient vlmClient,
            ObjectMapper objectMapper,
            AiJobLeaseHeartbeatService heartbeatService
    ) {

        this.aiJobService = aiJobService;

        this.objectService = objectService;

        this.vlmClient = vlmClient;

        this.objectMapper = objectMapper;

        this.heartbeatService = heartbeatService;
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

            Optional<AiJob> nextJob =
                    aiJobService.claimNextQueuedJob(
                            AiJobType.IMAGE_ANALYSIS
                    );

            if (nextJob.isEmpty()) {
                return;
            }

            AiJob job = nextJob.get();

            UUID leaseToken = job.getLeaseToken();

            if (leaseToken == null) {

                log.error(
                        "Claimed VLM job {} has no lease token. "
                                + "The job cannot safely be processed.",
                        job.getId()
                );

                return;
            }

            log.info(
                    "Claimed VLM image-analysis job {}.",
                    job.getId()
            );

            /*
             * Start lease renewal immediately after claiming.
             *
             * The heartbeat automatically stops when processing
             * finishes or an exception exits this block.
             */
            try (Lease lease = heartbeatService.start(
                    job.getId(),
                    leaseToken
            )) {

                processClaimedJob(job, lease);
            }

        } catch (AiJobLeaseLostException exception) {

            log.warn(
                    "VLM worker lost lease ownership while processing a job.",
                    exception
            );

        } catch (Exception exception) {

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
    /**
     * Processes a claimed job while maintaining its lease.
     *
     * All progress and completion operations use the lease token.
     * This prevents an expired worker from modifying a job claimed
     * by another worker.
     */
    private void processClaimedJob(
            AiJob job,
            Lease lease
    ) {

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        try {

            // STEP 1: Verify the job is still eligible for processing.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {

                log.info(
                        "VLM job {} is no longer running.",
                        jobId
                );

                return;
            }

            if (!updateProgress(
                    job,
                    lease,
                    5,
                    "Preparing image analysis."
            )) {
                return;
            }


            // STEP 2: Validate the input object.

            UUID inputObjectId = job.getInputObjectId();

            if (inputObjectId == null) {

                throw new IllegalArgumentException(
                        "Image-analysis job does not contain an input object."
                );
            }

            ObjectDownload download = objectService.download(
                    inputObjectId,
                    job.getOwnerId()
            );

            Resource resource = download.resource();

            byte[] imageBytes;

            try {

                // Update progress after downloading the object.
                // If cancellation or lease loss prevents further processing,
                // the finally block still cleans up the downloaded resource.
                if (!updateProgress(
                        job,
                        lease,
                        20,
                        "Retrieved input image."
                )) {
                    return;
                }

                // Read the stored image.
                try (InputStream inputStream =
                             resource.getInputStream()) {

                    imageBytes = inputStream.readNBytes(
                            MAX_IMAGE_SIZE_BYTES + 1
                    );
                }

            } finally {

                // Delete temporary distributed-download files even when
                // the stream was never opened.
                if (resource instanceof RequestCompletionCleanup cleanup) {

                    try {

                        cleanup.cleanup();

                    } catch (IOException cleanupException) {

                        log.warn(
                                "Unable to clean downloaded resource for VLM job {}.",
                                jobId,
                                cleanupException
                        );
                    }
                }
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

            String filename =
                    download.metadata().getOriginalFilename();

            String contentType =
                    download.metadata().getContentType();


            // STEP 4: Parse image-analysis parameters.

            ImageAnalysisParameters parameters =
                    parseParameters(job.getRequestPayload());

            if (!updateProgress(
                    job,
                    lease,
                    35,
                    "Image prepared. Sending request to PaliGemma."
            )) {
                return;
            }


            // STEP 5: Check cancellation and lease ownership.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {

                log.info(
                        "VLM job {} was cancelled before inference.",
                        jobId
                );

                return;
            }


            // STEP 6: Perform VLM inference.

            log.info(
                    "Sending image-analysis job {} to FastAPI.",
                    jobId
            );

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


            // STEP 7: Verify ownership after inference.

            /*
             * Inference may take longer than the original lease.
             *
             * The heartbeat renews the lease during inference.
             * If renewal fails, this check prevents the worker
             * from attempting to publish an obsolete result.
             */
            lease.assertOwned();

            if (stopIfNotRunning(job)) {

                log.info(
                        "VLM job {} is no longer running after inference.",
                        jobId
                );

                return;
            }


            // STEP 8: Complete using the original lease token.

            aiJobService.completeImageAnalysisAndQueueIndexing(
                    jobId,
                    leaseToken,
                    result.answer()
            );

            log.info(
                    "VLM job {} completed successfully. Generation time: {} seconds.",
                    jobId,
                    result.generationTimeSeconds()
            );

        } catch (AiJobLeaseLostException exception) {

            /*
             * Never attempt failure or retry updates after losing ownership.
             *
             * Another worker may already be processing this job.
             */

            try {
                stopIfNotRunning(job);
            } catch (Exception cancellationCheckException) {
                log.warn(
                        "Could not inspect cancellation state for VLM job {}.",
                        jobId,
                        cancellationCheckException
                );
            }


            log.warn(
                    "Stopping VLM job {} because its lease ownership was lost.",
                    jobId,
                    exception
            );

        } catch (IllegalArgumentException exception) {

            if (stopIfNotRunning(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "INVALID_IMAGE_ANALYSIS_REQUEST",
                    "The image-analysis request contains invalid input.",
                    false,
                    exception
            );

        } catch (Exception exception) {

            if (stopIfNotRunning(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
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
     * Checks the latest database state before the worker proceeds.
     *
     * If cancellation has been requested, the worker acknowledges it
     * using its original lease token.
     *
     * @return true when processing must stop
     */
    private boolean stopIfNotRunning(AiJob originalJob) {

        AiJob currentJob = aiJobService.getJobForWorker(
                originalJob.getId(),
                originalJob.getOwnerId()
        );

        if (currentJob.getStatus() == AiJobStatus.CANCELLING) {

            try {

                aiJobService.acknowledgeCancellation(
                        originalJob.getId(),
                        originalJob.getLeaseToken()
                );

                log.info(
                        "VLM job {} acknowledged cancellation.",
                        originalJob.getId()
                );

            } catch (AiJobLeaseLostException exception) {

                log.warn(
                        "VLM job {} could not acknowledge cancellation "
                                + "because its lease is no longer valid.",
                        originalJob.getId(),
                        exception
                );
            }

            return true;
        }

        return currentJob.getStatus() != AiJobStatus.RUNNING;
    }

    /**
     * Updates progress only while the job remains active.
     *
     * Returns false when cancellation or another terminal transition
     * prevents further processing.
     */
    private boolean updateProgress(
            AiJob job,
            Lease lease,
            int progressPercent,
            String statusMessage
    ) {

        if (stopIfNotRunning(job)) {
            return false;
        }

        lease.assertOwned();

        try {

            aiJobService.updateProgress(
                    job.getId(),
                    job.getLeaseToken(),
                    progressPercent,
                    statusMessage
            );

            return true;

        } catch (AiJobLeaseLostException exception) {

            /*
             * Cancellation may have happened between our status check
             * and the actual database progress update.
             */
            if (stopIfNotRunning(job)) {
                return false;
            }

            throw exception;
        }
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
    /**
     * Records a processing failure and optionally schedules a retry.
     *
     * The operation verifies lease ownership and performs the failure
     * and retry transitions atomically.
     */
    private void handleFailure(
            AiJob job,
            Lease lease,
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

            // Do not modify job state if heartbeat ownership was lost.
            lease.assertOwned();

            Instant retryAt = null;

            int attemptCount = job.getAttemptCount();
            int maxAttempts = job.getMaxAttempts();

            if (retryable && attemptCount < maxAttempts) {

                long retryDelaySeconds =
                        calculateRetryDelay(attemptCount);

                retryAt = Instant.now().plusSeconds(
                        retryDelaySeconds
                );
            }

            /*
             * The service verifies the lease token and current expiration.
             *
             * Failure and retry scheduling happen in one transaction.
             */
            aiJobService.failJobAndMaybeScheduleRetry(
                    jobId,
                    job.getLeaseToken(),
                    errorCode,
                    safeErrorMessage,
                    retryAt
            );

            if (retryAt != null) {

                log.info(
                        "Scheduled retry for VLM job {} at {}.",
                        jobId,
                        retryAt
                );

            } else {

                log.info(
                        "VLM job {} has been marked as failed.",
                        jobId
                );
            }

        } catch (AiJobLeaseLostException exceptionDuringHandling) {

            try {
                stopIfNotRunning(job);
            } catch (Exception cancellationCheckException) {
                log.warn(
                        "Could not inspect cancellation state for VLM job {}.",
                        jobId,
                        cancellationCheckException
                );
            }

            log.warn(
                    "Skipping failure update for job {} because its lease was lost.",
                    jobId,
                    exceptionDuringHandling
            );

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