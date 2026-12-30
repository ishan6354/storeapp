package com.stranger.application.ai.worker;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagIndexingResponse;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.ai.rag.service.DocumentIndexPublicationService;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobLeaseHeartbeatService.Lease;
import com.stranger.application.ai.service.AiJobLeaseLostException;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;


/**
 * Processes internal image-indexing jobs.
 *
 * Processing pipeline:
 *
 * 1. Claim an IMAGE_INDEXING job.
 * 2. Validate its IMAGE manifest.
 * 3. Retrieve authoritative image metadata from PostgreSQL.
 * 4. Retrieve the completed internal VLM description.
 * 5. Send the description to Python RAG.
 * 6. Publish the image index transactionally.
 *
 * IMPORTANT:
 *
 * This worker never downloads or reads the original image.
 * The VLM description is used internally for embedding generation.
 * It is never returned through a public API.
 *
 * The worker reuses StoreApp's existing:
 *
 * - Atomic AI-job claiming.
 * - Lease heartbeat and ownership fencing.
 * - Cancellation acknowledgement.
 * - Retry and failure transitions.
 * - Transactional index publication.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        prefix = "storeapp.ai.rag.worker",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class ImageIndexingWorker {

    private static final int MINIMUM_PROGRESS = 5;

    private final AiJobService aiJobService;

    private final RagClient ragClient;

    private final DocumentIndexVersionRepository indexVersionRepository;

    private final DocumentIndexPublicationService publicationService;

    private final AiJobLeaseHeartbeatService heartbeatService;

    private final ObjectMapper objectMapper;

    @Value("${storeapp.rag.cleanup.enabled:true}")
    private boolean ragCleanupEnabled = true;


    public ImageIndexingWorker(
            AiJobService aiJobService,
            RagClient ragClient,
            DocumentIndexVersionRepository indexVersionRepository,
            DocumentIndexPublicationService publicationService,
            AiJobLeaseHeartbeatService heartbeatService,
            ObjectMapper objectMapper
    ) {

        this.aiJobService = aiJobService;
        this.ragClient = ragClient;
        this.indexVersionRepository = indexVersionRepository;
        this.publicationService = publicationService;
        this.heartbeatService = heartbeatService;
        this.objectMapper = objectMapper;
    }


    // ============================================================
    // 1. POLL THE IMAGE-INDEXING QUEUE
    // ============================================================

    /**
     * Processes at most one available image-indexing job.
     *
     * PostgreSQL atomically claims the job, preventing multiple
     * StoreApp coordinators from processing the same attempt.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.rag.image-worker.poll-delay-ms:3000}",
            scheduler = "taskScheduler"
    )
    public void processNextJob() {

        if (!ragCleanupEnabled || !ragClient.isConfigured()) {
            return;
        }

        try {

            Optional<AiJob> nextJob =
                    aiJobService.claimNextQueuedJob(
                            AiJobType.IMAGE_INDEXING
                    );

            if (nextJob.isEmpty()) {
                return;
            }

            AiJob job = nextJob.get();

            UUID leaseToken = job.getLeaseToken();

            if (leaseToken == null) {

                log.error(
                        "Claimed image-indexing job {} has no lease token.",
                        job.getId()
                );

                return;
            }

            log.info(
                    "Claimed image-indexing job {}. Attempt: {}",
                    job.getId(),
                    job.getAttemptCount()
            );

            try (Lease lease = heartbeatService.start(
                    job.getId(),
                    leaseToken
            )) {

                processClaimedJob(job, lease);
            }

        } catch (AiJobLeaseLostException exception) {

            log.warn(
                    "Image worker lost ownership of an indexing job.",
                    exception
            );

        } catch (Exception exception) {

            log.error(
                    "Unexpected error while polling the image-indexing queue.",
                    exception
            );
        }
    }


    // ============================================================
    // 2. PROCESS A CLAIMED IMAGE-INDEXING JOB
    // ============================================================

    private void processClaimedJob(
            AiJob job,
            Lease lease
    ) {

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        try {

            // ----------------------------------------------------
            // STEP 1: VERIFY LEASE OWNERSHIP
            // ----------------------------------------------------

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            if (!updateProgress(
                    job,
                    lease,
                    5,
                    "Preparing image indexing."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 2: VALIDATE THE AI JOB
            // ----------------------------------------------------

            if (job.getJobType() != AiJobType.IMAGE_INDEXING) {

                throw new IllegalArgumentException(
                        "Image worker received an unsupported job type."
                );
            }

            UUID objectId = job.getInputObjectId();

            if (objectId == null || job.getOwnerId() == null) {

                throw new IllegalArgumentException(
                        "Image-indexing job identifiers are missing."
                );
            }

            if (job.getAttemptCount() < 1) {

                throw new IllegalArgumentException(
                        "Image-indexing attempt number is invalid."
                );
            }

            // ----------------------------------------------------
            // STEP 3: RETRIEVE THE PARENT VLM JOB IDENTIFIER
            // ----------------------------------------------------

            UUID sourceAnalysisJobId =
                    extractSourceAnalysisJobId(
                            job.getRequestPayload()
                    );

            if (!updateProgress(
                    job,
                    lease,
                    15,
                    "Validated image-analysis reference."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 4: LOAD AND VALIDATE THE IMAGE MANIFEST
            // ----------------------------------------------------

            DocumentIndexVersion manifest =
                    indexVersionRepository.findByAiJobId(jobId)
                            .orElseThrow(() ->
                                    new IllegalArgumentException(
                                            "Image-indexing manifest was not found."
                                    )
                            );

            validateManifest(job, manifest);

            if (!updateProgress(
                    job,
                    lease,
                    25,
                    "Validated image-indexing manifest."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 5: RETRIEVE AUTHORITATIVE IMAGE METADATA
            // ----------------------------------------------------

            /*
             * This is a direct database metadata lookup.
             *
             * Do not replace this with ObjectService.download().
             * Image indexing only needs the original object's
             * identity, filename, MIME type and checksum.
             */
            StoredObject metadata =
                    aiJobService.getActiveImageForIndexing(
                            job.getOwnerId(),
                            objectId
                    );

            validateStoredImage(
                    job,
                    manifest,
                    metadata
            );

            if (!updateProgress(
                    job,
                    lease,
                    40,
                    "Validated stored image metadata."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 6: RETRIEVE THE INTERNAL VLM DESCRIPTION
            // ----------------------------------------------------

            /*
             * This description belongs to the completed parent
             * IMAGE_ANALYSIS job.
             *
             * It is retrieved only for internal indexing and
             * is never written into a public response.
             */
            String description =
                    aiJobService.getImageDescriptionForIndexing(
                            job.getOwnerId(),
                            objectId,
                            sourceAnalysisJobId
                    );

            if (description == null || description.isBlank()) {

                throw new IllegalArgumentException(
                        "Completed image analysis has no usable description."
                );
            }

            // ----------------------------------------------------
            // STEP 7: CHECK LEASE AND CANCELLATION
            // ----------------------------------------------------

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            if (!updateProgress(
                    job,
                    lease,
                    55,
                    "Preparing image description for indexing."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 8: SEND DESCRIPTION TO PYTHON RAG
            // ----------------------------------------------------

            /*
             * Only the VLM description and trusted metadata are sent.
             *
             * The original image is never downloaded, copied,
             * or uploaded to Python by this worker.
             */
            RagIndexingResponse response =
                    ragClient.indexImageDescription(
                            description,
                            metadata.getOriginalFilename(),
                            job.getOwnerId(),
                            objectId,
                            jobId,
                            manifest.getId(),
                            job.getAttemptCount(),
                            manifest.getDocumentChecksum()
                    );

            // ----------------------------------------------------
            // STEP 9: VALIDATE RESPONSE AND OWNERSHIP
            // ----------------------------------------------------

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            validateIndexingResponse(
                    job,
                    manifest,
                    metadata,
                    response
            );

            if (!updateProgress(
                    job,
                    lease,
                    90,
                    "Image indexed. Publishing its version."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 10: PUBLISH THE IMAGE INDEX
            // ----------------------------------------------------

            /*
             * This transaction:
             *
             * - Locks the source object.
             * - Locks the AI job.
             * - Locks the image-indexing manifest.
             * - Revalidates the lease and attempt number.
             * - Publishes the IMAGE index version.
             * - Completes the AI job atomically.
             *
             * Do not call completeJob() separately.
             */
            lease.assertOwned();

            DocumentIndexVersion publishedVersion =
                    publicationService.publish(
                            manifest.getId(),
                            leaseToken,
                            job.getAttemptCount(),
                            response.chunksIndexed()
                    );

            log.info(
                    "Image indexing completed. Job: {}, version: {}, chunks: {}",
                    jobId,
                    publishedVersion.getId(),
                    response.chunksIndexed()
            );

        } catch (AiJobLeaseLostException exception) {

            /*
             * Never update state after losing lease ownership.
             */
            log.warn(
                    "Stopping image-indexing job {} because lease ownership was lost.",
                    jobId,
                    exception
            );

        } catch (IllegalArgumentException exception) {

            if (stopIfNotRunningSafely(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "INVALID_IMAGE_INDEXING_REQUEST",
                    "The image does not satisfy image-indexing requirements.",
                    false,
                    exception
            );

        } catch (Exception exception) {

            if (stopIfNotRunningSafely(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "IMAGE_INDEXING_FAILED",
                    "The image description could not be indexed.",
                    true,
                    exception
            );
        }
    }


    // ============================================================
    // 3. PARSE THE PARENT VLM JOB IDENTIFIER
    // ============================================================

    private UUID extractSourceAnalysisJobId(String requestPayload) {

        if (requestPayload == null || requestPayload.isBlank()) {

            throw new IllegalArgumentException(
                    "Image-indexing request payload is missing."
            );
        }

        try {

            JsonNode root = objectMapper.readTree(requestPayload);

            if (root == null
                    || !root.isObject()
                    || root.size() != 1) {

                throw new IllegalArgumentException(
                        "Image-indexing request payload is invalid."
                );
            }

            JsonNode sourceJobNode =
                    root.get("sourceAnalysisJobId");

            if (sourceJobNode == null || !sourceJobNode.isString()) {

                throw new IllegalArgumentException(
                        "Source image-analysis job identifier is missing."
                );
            }

            String identifier = sourceJobNode.asString();

            if (identifier == null || identifier.isBlank()) {

                throw new IllegalArgumentException(
                        "Source image-analysis job identifier is empty."
                );
            }

            try {

                return UUID.fromString(identifier);

            } catch (IllegalArgumentException exception) {

                throw new IllegalArgumentException(
                        "Source image-analysis job identifier is invalid.",
                        exception
                );
            }

        } catch (JacksonException exception) {

            throw new IllegalArgumentException(
                    "Image-indexing request payload contains invalid JSON.",
                    exception
            );
        }
    }


    // ============================================================
    // 4. VALIDATE THE IMAGE MANIFEST
    // ============================================================

    private void validateManifest(
            AiJob job,
            DocumentIndexVersion manifest
    ) {

        if (!Objects.equals(
                manifest.getAiJobId(),
                job.getId()
        )) {

            throw new IllegalArgumentException(
                    "Manifest and AI job identifiers do not match."
            );
        }

        if (!Objects.equals(
                manifest.getOwnerId(),
                job.getOwnerId()
        )) {

            throw new IllegalArgumentException(
                    "Manifest and AI job owners do not match."
            );
        }

        if (!Objects.equals(
                manifest.getObjectId(),
                job.getInputObjectId()
        )) {

            throw new IllegalArgumentException(
                    "Manifest and AI job objects do not match."
            );
        }

        if (manifest.getSourceType() != DocumentSourceType.IMAGE) {

            throw new IllegalArgumentException(
                    "Manifest does not represent an image."
            );
        }

        if (manifest.getStatus() != DocumentIndexStatus.INDEXING) {

            throw new IllegalArgumentException(
                    "Image manifest is not available for indexing."
            );
        }

        String checksum = manifest.getDocumentChecksum();

        if (checksum == null
                || !checksum.matches("[0-9a-fA-F]{64}")) {

            throw new IllegalArgumentException(
                    "Image manifest contains an invalid checksum."
            );
        }
    }


    // ============================================================
    // 5. VALIDATE STORED IMAGE METADATA
    // ============================================================

    private void validateStoredImage(
            AiJob job,
            DocumentIndexVersion manifest,
            StoredObject metadata
    ) {

        if (metadata == null) {

            throw new IllegalStateException(
                    "StoreApp returned no image metadata."
            );
        }

        if (!Objects.equals(
                metadata.getId(),
                job.getInputObjectId()
        )) {

            throw new IllegalArgumentException(
                    "Stored image identifier does not match the AI job."
            );
        }

        if (!Objects.equals(
                metadata.getOwnerId(),
                job.getOwnerId()
        )) {

            throw new IllegalArgumentException(
                    "Stored image belongs to another owner."
            );
        }

        if (metadata.getStatus() != ObjectStatus.ACTIVE) {

            throw new IllegalArgumentException(
                    "Only ACTIVE images can be indexed."
            );
        }

        String contentType = metadata.getContentType();

        if (contentType == null
                || !contentType.toLowerCase(java.util.Locale.ROOT)
                .startsWith("image/")) {

            throw new IllegalArgumentException(
                    "Stored object is not an image."
            );
        }

        if (metadata.getSizeBytes() <= 0) {

            throw new IllegalArgumentException(
                    "Stored image is empty."
            );
        }

        String checksum = metadata.getChecksumSha256();

        if (checksum == null
                || !checksum.equalsIgnoreCase(
                        manifest.getDocumentChecksum()
                )) {

            throw new IllegalArgumentException(
                    "Stored image checksum does not match the manifest."
            );
        }

        String filename = metadata.getOriginalFilename();

        if (filename == null
                || filename.isBlank()) {

            throw new IllegalArgumentException(
                    "Stored image filename is missing."
            );
        }
    }


    // ============================================================
    // 6. VALIDATE THE PYTHON RAG RESPONSE
    // ============================================================

    private void validateIndexingResponse(
            AiJob job,
            DocumentIndexVersion manifest,
            StoredObject metadata,
            RagIndexingResponse response
    ) {

        if (response == null) {

            throw new IllegalStateException(
                    "Python RAG returned no image-indexing response."
            );
        }

        if (!Objects.equals(
                response.ownerId(),
                job.getOwnerId()
        )
                || !Objects.equals(
                        response.objectId(),
                        job.getInputObjectId()
                )
                || !Objects.equals(
                        response.aiJobId(),
                        job.getId()
                )
                || !Objects.equals(
                        response.indexVersionId(),
                        manifest.getId()
                )) {

            throw new IllegalStateException(
                    "Python RAG response identifiers do not match the indexing request."
            );
        }

        if (response.attemptNumber() != job.getAttemptCount()) {

            throw new IllegalStateException(
                    "Python RAG response attempt number does not match."
            );
        }

        if (!Objects.equals(
                response.filename(),
                metadata.getOriginalFilename()
        )) {

            throw new IllegalStateException(
                    "Python RAG response filename does not match."
            );
        }

        if (response.documentChecksum() == null
                || !response.documentChecksum().equalsIgnoreCase(
                        manifest.getDocumentChecksum()
                )) {

            throw new IllegalStateException(
                    "Python RAG response checksum does not match."
            );
        }

        if (!"image".equals(response.sourceType())) {

            throw new IllegalStateException(
                    "Python RAG returned an unexpected source type."
            );
        }

        if (!"COMPLETED".equals(response.status())) {

            throw new IllegalStateException(
                    "Python RAG did not complete image indexing."
            );
        }

        if (response.chunksIndexed() <= 0
                || response.bytesIndexed() <= 0) {

            throw new IllegalStateException(
                    "Python RAG returned an empty image index."
            );
        }
    }


    // ============================================================
    // 7. CHECK JOB CANCELLATION
    // ============================================================

    /**
     * Internal AI jobs must be retrieved through getJobForWorker().
     *
     * Public getJob() intentionally hides internal pipeline jobs.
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
                        "Image-indexing job {} acknowledged cancellation.",
                        originalJob.getId()
                );

            } catch (AiJobLeaseLostException exception) {

                log.warn(
                        "Image-indexing job {} could not acknowledge cancellation.",
                        originalJob.getId(),
                        exception
                );
            }

            return true;
        }

        return currentJob.getStatus() != AiJobStatus.RUNNING;
    }


    private boolean stopIfNotRunningSafely(AiJob job) {

        try {

            return stopIfNotRunning(job);

        } catch (Exception exception) {

            log.warn(
                    "Could not inspect cancellation state for image-indexing job {}.",
                    job.getId(),
                    exception
            );

            return false;
        }
    }


    // ============================================================
    // 8. UPDATE JOB PROGRESS
    // ============================================================

    private boolean updateProgress(
            AiJob job,
            Lease lease,
            int progress,
            String message
    ) {

        if (progress < MINIMUM_PROGRESS || progress > 100) {

            throw new IllegalArgumentException(
                    "Image-indexing progress is outside its permitted range."
            );
        }

        if (stopIfNotRunning(job)) {
            return false;
        }

        lease.assertOwned();

        try {

            aiJobService.updateProgress(
                    job.getId(),
                    job.getLeaseToken(),
                    progress,
                    message
            );

            return true;

        } catch (AiJobLeaseLostException exception) {

            if (stopIfNotRunningSafely(job)) {
                return false;
            }

            throw exception;
        }
    }


    // ============================================================
    // 9. HANDLE PROCESSING FAILURE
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

        /*
         * Never log the VLM description or include it in a failure
         * message. Only the job identifier and exception are logged.
         */
        log.error(
                "Image indexing failed for job {}.",
                jobId,
                exception
        );

        try {

            lease.assertOwned();

            Instant retryAt = null;

            int attemptCount = job.getAttemptCount();
            int maxAttempts = job.getMaxAttempts();

            if (retryable && attemptCount < maxAttempts) {

                retryAt = Instant.now().plusSeconds(
                        calculateRetryDelay(attemptCount)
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
                        "Scheduled image-indexing retry for job {} at {}.",
                        jobId,
                        retryAt
                );

            } else {

                log.warn(
                        "Image-indexing job {} reached a terminal failure.",
                        jobId
                );
            }

        } catch (AiJobLeaseLostException exceptionDuringHandling) {

            log.warn(
                    "Skipping image-indexing failure update for {} because its lease was lost.",
                    jobId,
                    exceptionDuringHandling
            );

        } catch (Exception handlingException) {

            log.error(
                    "Failed to update image-indexing failure state for {}.",
                    jobId,
                    handlingException
            );
        }
    }


    // ============================================================
    // 10. RETRY DELAY
    // ============================================================

    private long calculateRetryDelay(int attemptCount) {

        int exponent = Math.min(
                Math.max(attemptCount - 1, 0),
                4
        );

        return Math.min(
                5L * (1L << exponent),
                60L
        );
    }
}