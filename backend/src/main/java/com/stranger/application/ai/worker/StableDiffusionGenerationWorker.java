package com.stranger.application.ai.worker;

import com.stranger.application.ai.client.StableDiffusionClient;
import com.stranger.application.ai.client.StableDiffusionClientException;
import com.stranger.application.ai.client.StableDiffusionGeneratorBusyException;
import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.dto.response.StableDiffusionGenerationResponse;
import com.stranger.application.ai.service.AiImagePreviewCompletionService;
import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobLeaseLostException;
import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.ai.service.AiJobLeaseHeartbeatService.Lease;
import com.stranger.application.storage.AiImagePreviewStorageService;
import com.stranger.application.storage.AiImagePreviewStorageService.StagedPreview;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import java.time.Duration;
import java.time.Instant;

import java.util.Optional;
import java.util.UUID;


/**
 * Background worker responsible for Stable Diffusion image generation.
 *
 * Generated images are stored as temporary previews.
 *
 * No permanent StoreApp object is created until the owner
 * explicitly saves a preview.
 *
 * This worker reuses StoreApp's existing AI queue, leases,
 * cancellation, retry and progress infrastructure.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        prefix = "storeapp.ai.stable-diffusion.worker",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class StableDiffusionGenerationWorker {


    // ============================================================
    // CONFIGURATION
    // ============================================================

    private static final int DEFAULT_INFERENCE_STEPS = 50;

    private static final double DEFAULT_GUIDANCE_SCALE = 7.5;

    private static final boolean DEFAULT_CLASSIFIER_FREE_GUIDANCE = true;

    private static final int MAX_PROMPT_LENGTH = 2000;

    private static final int MAX_RETRY_DELAY_SECONDS = 60;

    private static final int GENERATOR_BUSY_DEFERRAL_SECONDS = 5;

    @Value("${storeapp.ai.stable-diffusion.preview-ttl:24h}")
    private Duration previewTtl = Duration.ofHours(24);


    // ============================================================
    // DEPENDENCIES
    // ============================================================

    private final AiJobService aiJobService;

    private final StableDiffusionClient stableDiffusionClient;

    private final AiImagePreviewStorageService previewStorage;

    private final AiImagePreviewCompletionService previewCompletionService;

    private final ObjectMapper objectMapper;

    private final AiJobLeaseHeartbeatService heartbeatService;


    public StableDiffusionGenerationWorker(
            AiJobService aiJobService,
            StableDiffusionClient stableDiffusionClient,
            AiImagePreviewStorageService previewStorage,
            AiImagePreviewCompletionService previewCompletionService,
            ObjectMapper objectMapper,
            AiJobLeaseHeartbeatService heartbeatService
    ) {

        this.aiJobService = aiJobService;
        this.stableDiffusionClient = stableDiffusionClient;
        this.previewStorage = previewStorage;
        this.previewCompletionService = previewCompletionService;
        this.objectMapper = objectMapper;
        this.heartbeatService = heartbeatService;
    }


    // ============================================================
    // 1. POLL THE AI JOB QUEUE
    // ============================================================

    /**
     * Claims and processes at most one image-generation job.
     *
     * This method deliberately uses the same single-thread scheduler
     * as the VLM worker so the two GPU inference services cannot
     * execute their model requests concurrently.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.stable-diffusion.worker.poll-delay-ms:2000}",
            scheduler = "vlmTaskScheduler"
    )
    public void processNextJob() {

        try {

            Optional<AiJob> nextJob =
                    aiJobService.claimNextQueuedJob(
                            AiJobType.IMAGE_GENERATION
                    );

            if (nextJob.isEmpty()) {
                return;
            }

            AiJob job = nextJob.get();

            UUID leaseToken = job.getLeaseToken();

            if (leaseToken == null) {

                log.error(
                        "Claimed image-generation job {} has no lease token.",
                        job.getId()
                );

                return;
            }

            log.info(
                    "Claimed Stable Diffusion job {}.",
                    job.getId()
            );

            // Renew the lease independently while inference is running.
            try (Lease lease = heartbeatService.start(
                    job.getId(),
                    leaseToken
            )) {

                processClaimedJob(job, lease);
            }

        } catch (AiJobLeaseLostException exception) {

            log.warn(
                    "Stable Diffusion worker lost lease ownership.",
                    exception
            );

        } catch (Exception exception) {

            log.error(
                    "Unexpected error while polling image-generation jobs.",
                    exception
            );
        }
    }


    // ============================================================
    // 2. PROCESS A CLAIMED JOB
    // ============================================================

    private void processClaimedJob(
            AiJob job,
            Lease lease
    ) {

        UUID jobId = job.getId();

        UUID leaseToken = job.getLeaseToken();

        StagedPreview stagedPreview = null;

        try {

            // STEP 1: Check lease and cancellation state.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            if (!updateProgress(
                    job,
                    lease,
                    5,
                    "Preparing image-generation request."
            )) {
                return;
            }


            // STEP 2: Parse and validate generation parameters.

            GenerationParameters parameters =
                    parseParameters(job.getRequestPayload());

            if (!updateProgress(
                    job,
                    lease,
                    15,
                    "Generation request validated."
            )) {
                return;
            }


            // STEP 3: Verify ownership before inference.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            log.info(
                    "Starting Stable Diffusion inference for job {}.",
                    jobId
            );


            // STEP 4: Generate the PNG.

            StableDiffusionGenerationResponse result =
                    stableDiffusionClient.generate(
                            parameters.prompt(),
                            parameters.negativePrompt(),
                            parameters.numInferenceSteps(),
                            parameters.guidanceScale(),
                            parameters.seed(),
                            parameters.classifierFreeGuidance()
                    );


            // STEP 5: Verify ownership after inference.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            if (!updateProgress(
                    job,
                    lease,
                    85,
                    "Image generated. Preparing temporary preview."
            )) {
                return;
            }


            // STEP 6: Write the PNG into a unique staging file.

            UUID previewId = UUID.randomUUID();

            try (ByteArrayInputStream input =
                         new ByteArrayInputStream(result.pngBytes())) {

                stagedPreview = previewStorage.stage(
                        previewId,
                        leaseToken,
                        input
                );
            }


            // STEP 7: Verify ownership immediately before publication.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }


            // STEP 8: Publish preview and complete the job transactionally.

            Instant expiresAt = Instant.now().plus(previewTtl);

            previewCompletionService.completeWithPreview(
                    jobId,
                    leaseToken,
                    stagedPreview,
                    result.width(),
                    result.height(),
                    result.generationSeed(),
                    result.generationDurationMs(),
                    expiresAt
            );

            log.info(
                    "Stable Diffusion job {} completed. Preview: {}, seed: {}.",
                    jobId,
                    previewId,
                    result.generationSeed()
            );

        } catch (AiJobLeaseLostException exception) {

            // Never modify job state after losing lease ownership.
            log.warn(
                    "Stopping image-generation job {} because its lease was lost.",
                    jobId,
                    exception
            );

        } catch (StableDiffusionGeneratorBusyException exception) {

            if (stopIfNotRunning(job)) {
                return;
            }

            try {

                // Confirm ownership before changing the job's lifecycle.
                lease.assertOwned();

                Instant availableAt = Instant.now().plusSeconds(
                        GENERATOR_BUSY_DEFERRAL_SECONDS
                );

                aiJobService.deferImageGenerationForGeneratorBusy(
                        jobId,
                        leaseToken,
                        availableAt
                );

                log.info(
                        "Deferred Stable Diffusion job {} until {} because the generator is busy.",
                        jobId,
                        availableAt
                );

            } catch (AiJobLeaseLostException leaseException) {

                // A worker that lost ownership must never defer the job.
                log.warn(
                        "Skipping generator-busy deferral for job {} because its lease was lost.",
                        jobId,
                        leaseException
                );
            }
        } catch (StableDiffusionClientException exception) {

            if (stopIfNotRunning(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "STABLE_DIFFUSION_REQUEST_FAILED",
                    "The image-generation request could not be completed.",
                    exception.isRetryable(),
                    exception
            );

        } catch (IllegalArgumentException exception) {

            if (stopIfNotRunning(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "INVALID_IMAGE_GENERATION_REQUEST",
                    "The image-generation request contains invalid parameters.",
                    false,
                    exception
            );

        } catch (IOException exception) {

            if (stopIfNotRunning(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "IMAGE_PREVIEW_STORAGE_FAILED",
                    "The generated image could not be stored as a temporary preview.",
                    true,
                    exception
            );

        } catch (Exception exception) {

            if (stopIfNotRunning(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "IMAGE_GENERATION_FAILED",
                    "Image generation could not be completed.",
                    true,
                    exception
            );

        } finally {

            // This is harmless after publication because the staging
            // file has already been moved to its final preview path.
            if (stagedPreview != null) {

                try {

                    previewStorage.discardStaged(stagedPreview);

                } catch (IOException exception) {

                    log.error(
                            "Could not remove staging file for image-generation job {}.",
                            jobId,
                            exception
                    );
                }
            }
        }
    }


    // ============================================================
    // 3. CHECK CURRENT JOB STATE AND CANCELLATION
    // ============================================================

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
                        "Image-generation job {} acknowledged cancellation.",
                        originalJob.getId()
                );

            } catch (AiJobLeaseLostException exception) {

                log.warn(
                        "Could not acknowledge cancellation for job {} because its lease was lost.",
                        originalJob.getId(),
                        exception
                );
            }

            return true;
        }

        return currentJob.getStatus() != AiJobStatus.RUNNING;
    }


    // ============================================================
    // 4. UPDATE JOB PROGRESS
    // ============================================================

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

            if (stopIfNotRunning(job)) {
                return false;
            }

            throw exception;
        }
    }


    // ============================================================
    // 5. PARSE GENERATION PARAMETERS
    // ============================================================

    private GenerationParameters parseParameters(
            String requestPayload
    ) {

        JsonNode root;

        try {

            root = objectMapper.readTree(
                    requestPayload == null || requestPayload.isBlank()
                            ? "{}"
                            : requestPayload
            );

        } catch (JacksonException exception) {

            throw new IllegalArgumentException(
                    "Image-generation parameters contain invalid JSON.",
                    exception
            );
        }

        if (root == null || !root.isObject()) {

            throw new IllegalArgumentException(
                    "Image-generation parameters must be a JSON object."
            );
        }

        String prompt = readText(
                root,
                "prompt",
                "prompt",
                null
        );

        String negativePrompt = readText(
                root,
                "negativePrompt",
                "negative_prompt",
                ""
        );

        int inferenceSteps = readInteger(
                root,
                "numInferenceSteps",
                "num_inference_steps",
                DEFAULT_INFERENCE_STEPS
        );

        double guidanceScale = readDouble(
                root,
                "guidanceScale",
                "guidance_scale",
                DEFAULT_GUIDANCE_SCALE
        );

        Long seed = readSeed(root);

        boolean classifierFreeGuidance = readBoolean(
                root,
                "classifierFreeGuidance",
                "classifier_free_guidance",
                DEFAULT_CLASSIFIER_FREE_GUIDANCE
        );

        if (prompt == null || prompt.isBlank()) {

            throw new IllegalArgumentException(
                    "Image-generation prompt is required."
            );
        }

        if (prompt.length() > MAX_PROMPT_LENGTH) {

            throw new IllegalArgumentException(
                    "Image-generation prompt cannot exceed 2000 characters."
            );
        }

        if (negativePrompt.length() > MAX_PROMPT_LENGTH) {

            throw new IllegalArgumentException(
                    "Negative prompt cannot exceed 2000 characters."
            );
        }

        if (inferenceSteps < 1 || inferenceSteps > 100) {

            throw new IllegalArgumentException(
                    "Inference steps must be between 1 and 100."
            );
        }

        if (!Double.isFinite(guidanceScale)
                || guidanceScale < 0
                || guidanceScale > 20) {

            throw new IllegalArgumentException(
                    "Guidance scale must be between 0 and 20."
            );
        }

        return new GenerationParameters(
                prompt.trim(),
                negativePrompt.trim(),
                inferenceSteps,
                guidanceScale,
                seed,
                classifierFreeGuidance
        );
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

        if (value == null || value.isNull()) {
            return defaultValue;
        }

        if (!value.isString()) {
            throw new IllegalArgumentException(
                    firstName + " must be a string."
            );
        }

        return value.asString();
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

        if (value == null || value.isNull()) {
            return defaultValue;
        }

        if (!value.isIntegralNumber()
                || !value.canConvertToInt()) {

            throw new IllegalArgumentException(
                    firstName + " must be an integer."
            );
        }

        return value.asInt();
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

        if (value == null || value.isNull()) {
            return defaultValue;
        }

        if (!value.isNumber()) {
            throw new IllegalArgumentException(
                    firstName + " must be numeric."
            );
        }

        double result = value.asDouble();

        if (!Double.isFinite(result)) {
            throw new IllegalArgumentException(
                    firstName + " must be finite."
            );
        }

        return result;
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

        if (value == null || value.isNull()) {
            return defaultValue;
        }

        if (!value.isBoolean()) {
            throw new IllegalArgumentException(
                    firstName + " must be a boolean."
            );
        }

        return value.asBoolean();
    }


    private Long readSeed(JsonNode root) {

        JsonNode value = findParameter(
                root,
                "seed",
                "seed"
        );

        if (value == null || value.isNull()) {
            return null;
        }

        if (!value.isIntegralNumber()
                || !value.canConvertToLong()) {

            throw new IllegalArgumentException(
                    "Generation seed must be a valid integer."
            );
        }

        long seed = value.asLong();

        if (seed < 0) {
            throw new IllegalArgumentException(
                    "Generation seed cannot be negative."
            );
        }

        return seed;
    }


    // ============================================================
    // 6. HANDLE PROCESSING FAILURE
    // ============================================================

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
                "Stable Diffusion processing failed for job {}.",
                jobId,
                exception
        );

        try {

            lease.assertOwned();

            Instant retryAt = null;

            if (retryable
                    && job.getAttemptCount() < job.getMaxAttempts()) {

                retryAt = Instant.now().plusSeconds(
                        calculateRetryDelay(job.getAttemptCount())
                );
            }

            aiJobService.failJobAndMaybeScheduleRetry(
                    jobId,
                    job.getLeaseToken(),
                    errorCode,
                    safeErrorMessage,
                    retryAt
            );

            if (retryAt != null) {

                log.info(
                        "Scheduled Stable Diffusion retry for job {} at {}.",
                        jobId,
                        retryAt
                );

            } else {

                log.info(
                        "Stable Diffusion job {} has been marked as failed.",
                        jobId
                );
            }

        } catch (AiJobLeaseLostException exceptionDuringHandling) {

            log.warn(
                    "Skipping failure update for Stable Diffusion job {} because its lease was lost.",
                    jobId,
                    exceptionDuringHandling
            );

        } catch (Exception handlingException) {

            log.error(
                    "Could not update failure state for Stable Diffusion job {}.",
                    jobId,
                    handlingException
            );
        }
    }


    private long calculateRetryDelay(int attemptCount) {

        int exponent = Math.min(
                Math.max(attemptCount - 1, 0),
                4
        );

        return Math.min(
                5L * (1L << exponent),
                MAX_RETRY_DELAY_SECONDS
        );
    }


    // ============================================================
    // 7. REQUEST PARAMETERS
    // ============================================================

    private record GenerationParameters(
            String prompt,
            String negativePrompt,
            int numInferenceSteps,
            double guidanceScale,
            Long seed,
            boolean classifierFreeGuidance
    ) {
    }
}
