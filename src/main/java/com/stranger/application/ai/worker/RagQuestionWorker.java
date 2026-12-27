package com.stranger.application.ai.worker;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagAnswerResponse;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.service.RagRetrievalService;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobLeaseHeartbeatService.Lease;
import com.stranger.application.ai.service.AiJobLeaseLostException;
import com.stranger.application.ai.service.AiJobService;

import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.time.Instant;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;


/**
 * Processes document-grounded RAG question-answering jobs.
 *
 * The worker reuses StoreApp's existing AI job infrastructure:
 *
 * - Atomic PostgreSQL job claiming.
 * - Lease heartbeat and ownership checks.
 * - Cancellation acknowledgement.
 * - Existing retry and failure transitions.
 * - Lease-fenced job completion.
 *
 * PostgreSQL determines which documents the owner can search.
 * Python RAG performs retrieval and answer generation.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        prefix = "storeapp.ai.rag.question-worker",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class RagQuestionWorker {

    private static final int DEFAULT_TOP_K = 5;

    private static final int MAX_TOP_K = 100;

    private static final int MAX_QUESTION_LENGTH = 8000;

    private final AiJobService aiJobService;

    private final RagRetrievalService retrievalService;

    private final AiJobLeaseHeartbeatService heartbeatService;

    private final ObjectMapper objectMapper;


    public RagQuestionWorker(
            AiJobService aiJobService,
            RagRetrievalService retrievalService,
            AiJobLeaseHeartbeatService heartbeatService,
            ObjectMapper objectMapper
    ) {

        this.aiJobService = aiJobService;
        this.retrievalService = retrievalService;
        this.heartbeatService = heartbeatService;
        this.objectMapper = objectMapper;
    }


    // ============================================================
    // 1. POLL THE QUESTION QUEUE
    // ============================================================

    /**
     * Processes at most one RAG question per execution.
     *
     * PostgreSQL atomically claims the job.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.rag.question-worker.poll-delay-ms:2000}",
            scheduler = "ragQuestionTaskScheduler"
    )
    public void processNextJob() {

        try {

            Optional<AiJob> nextJob =
                    aiJobService.claimNextQueuedJob(
                            AiJobType.RAG_QUESTION
                    );

            if (nextJob.isEmpty()) {
                return;
            }

            AiJob job = nextJob.get();

            UUID leaseToken = job.getLeaseToken();

            if (leaseToken == null) {

                log.error(
                        "Claimed RAG question job {} has no lease token.",
                        job.getId()
                );

                return;
            }

            log.info(
                    "Claimed RAG question job {}. Attempt: {}",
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
                    "RAG question worker lost lease ownership.",
                    exception
            );

        } catch (Exception exception) {

            log.error(
                    "Unexpected error while polling RAG question queue.",
                    exception
            );
        }
    }


    // ============================================================
    // 2. PROCESS A CLAIMED QUESTION
    // ============================================================

    private void processClaimedJob(
            AiJob job,
            Lease lease
    ) {

        UUID jobId = job.getId();

        UUID leaseToken = job.getLeaseToken();

        try {

            // STEP 1: Verify ownership and cancellation state.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            if (!updateProgress(
                    job,
                    lease,
                    5,
                    "Validating question parameters."
            )) {
                return;
            }


            // STEP 2: Validate the claimed job.

            if (job.getJobType() != AiJobType.RAG_QUESTION) {

                throw new IllegalArgumentException(
                        "RAG question worker received an unsupported job type."
                );
            }


            // STEP 3: Parse and validate the question parameters.

            QuestionParameters parameters =
                    parseParameters(job.getRequestPayload());

            /*
             * Compatibility behavior:
             *
             * If an input object ID was supplied when creating the job
             * and objectIds was not explicitly supplied in parameters,
             * restrict the search to that one object.
             */
            List<UUID> objectIds = parameters.objectIds();

            if (objectIds == null && job.getInputObjectId() != null) {
                objectIds = List.of(job.getInputObjectId());
            }


            if (!updateProgress(
                    job,
                    lease,
                    15,
                    "Question validated. Preparing document search."
            )) {
                return;
            }


            // STEP 4: Verify ownership immediately before the RAG request.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }


            // STEP 5: Retrieve documents and generate the answer.

            log.info(
                    "Generating RAG answer for job {}. Owner: {}",
                    jobId,
                    job.getOwnerId()
            );

            if (!updateProgress(
                    job,
                    lease,
                    25,
                    "Searching published documents and generating an answer."
            )) {
                return;
            }

            RagAnswerResponse answer =
                    retrievalService.answer(
                            job.getOwnerId(),
                            parameters.question(),
                            objectIds,
                            parameters.topK(),
                            parameters.sourceType()
                    );


            // STEP 6: Verify lease and cancellation after inference.

            /*
             * The external request may take a considerable amount
             * of time. Never publish an answer using a stale lease.
             */
            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }


            // STEP 7: Prepare the result payload.

            if (!updateProgress(
                    job,
                    lease,
                    90,
                    "Answer generated. Saving answer and citations."
            )) {
                return;
            }

            String resultPayload = serializeAnswer(answer);


            // STEP 8: Complete using the original lease token.

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            aiJobService.completeJob(
                    jobId,
                    leaseToken,
                    null,
                    resultPayload
            );

            log.info(
                    "RAG question job {} completed successfully. "
                            + "Sufficient evidence: {}. Sources: {}.",
                    jobId,
                    answer.hasSufficientEvidence(),
                    answer.sources().size()
            );

        } catch (AiJobLeaseLostException exception) {

            /*
             * Never update a job after losing ownership.
             * Another coordinator may already own the next attempt.
             */

            log.warn(
                    "Stopping RAG question job {} because lease ownership was lost.",
                    jobId,
                    exception
            );

            stopIfNotRunningSafely(job);

        } catch (IllegalArgumentException exception) {

            // Invalid stored parameters are not worth retrying.

            if (stopIfNotRunningSafely(job)) {
                return;
            }

            handleFailure(
                    job,
                    lease,
                    "INVALID_RAG_QUESTION_REQUEST",
                    "The RAG question request contains invalid parameters.",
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
                    "RAG_QUESTION_FAILED",
                    "The document-grounded question could not be answered.",
                    true,
                    exception
            );
        }
    }


    // ============================================================
    // 3. PARSE QUESTION PARAMETERS
    // ============================================================

    /**
     * Parses the JSON parameters stored in AiJob.requestPayload.
     *
     * Supported fields:
     *
     * question / query
     * objectIds / object_ids
     * topK / top_k
     * sourceType / source_type
     */
    private QuestionParameters parseParameters(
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
                    "AI job parameters contain invalid JSON.",
                    exception
            );
        }

        if (root == null || !root.isObject()) {

            throw new IllegalArgumentException(
                    "AI job parameters must be a JSON object."
            );
        }


        // Read the question.

        JsonNode questionNode = findParameter(
                root,
                "question",
                "query"
        );

        if (questionNode == null || !questionNode.isTextual()) {

            throw new IllegalArgumentException(
                    "A question is required."
            );
        }

        String question = questionNode.asText().trim();

        if (question.isBlank()) {

            throw new IllegalArgumentException(
                    "Question cannot be empty."
            );
        }

        if (question.length() > MAX_QUESTION_LENGTH) {

            throw new IllegalArgumentException(
                    "Question cannot exceed 8000 characters."
            );
        }


        // Read the requested object selection.

        List<UUID> objectIds = parseObjectIds(
                findParameter(root, "objectIds", "object_ids")
        );


        // Read topK.

        int topK = parseTopK(
                findParameter(root, "topK", "top_k")
        );


        // Read the source type.

        DocumentSourceType sourceType = parseSourceType(
                findParameter(root, "sourceType", "source_type")
        );

        return new QuestionParameters(
                question,
                objectIds,
                topK,
                sourceType
        );
    }


    /**
     * Returns the first matching parameter name.
     */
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


    /**
     * Parses an optional array of object UUIDs.
     *
     * null means all authorized published objects.
     * An empty array means no objects.
     */
    private List<UUID> parseObjectIds(JsonNode value) {

        if (value == null || value.isNull()) {
            return null;
        }

        if (!value.isArray()) {

            throw new IllegalArgumentException(
                    "objectIds must be an array of UUIDs."
            );
        }

        List<UUID> objectIds = new ArrayList<>();

        for (JsonNode item : value) {

            if (!item.isTextual()) {

                throw new IllegalArgumentException(
                        "Every object ID must be a UUID string."
                );
            }

            try {

                objectIds.add(
                        UUID.fromString(item.asText())
                );

            } catch (IllegalArgumentException exception) {

                throw new IllegalArgumentException(
                        "An object ID is invalid.",
                        exception
                );
            }
        }

        return List.copyOf(objectIds);
    }


    /**
     * Parses topK, defaulting to five sources.
     */
    private int parseTopK(JsonNode value) {

        if (value == null || value.isNull()) {
            return DEFAULT_TOP_K;
        }

        if (!value.isIntegralNumber()
                || !value.canConvertToInt()) {

            throw new IllegalArgumentException(
                    "topK must be an integer."
            );
        }

        int topK = value.asInt();

        if (topK < 1 || topK > MAX_TOP_K) {

            throw new IllegalArgumentException(
                    "topK must be between 1 and 100."
            );
        }

        return topK;
    }


    /**
     * Parses DOCUMENT or IMAGE source filtering.
     */
    private DocumentSourceType parseSourceType(JsonNode value) {

        if (value == null || value.isNull()) {
            return null;
        }

        if (!value.isTextual()) {

            throw new IllegalArgumentException(
                    "sourceType must be DOCUMENT or IMAGE."
            );
        }

        try {

            return DocumentSourceType.valueOf(
                    value.asText()
                            .trim()
                            .toUpperCase(Locale.ROOT)
            );

        } catch (IllegalArgumentException exception) {

            throw new IllegalArgumentException(
                    "sourceType must be DOCUMENT or IMAGE.",
                    exception
            );
        }
    }


    // ============================================================
    // 4. SERIALIZE THE ANSWER
    // ============================================================

    /**
     * Persists the answer and verified source metadata together.
     *
     * AiJob.resultPayload is already a TEXT column, so no database
     * migration is necessary.
     */
    private String serializeAnswer(RagAnswerResponse answer) {

        try {

            return objectMapper.writeValueAsString(answer);

        } catch (Exception exception) {

            throw new IllegalStateException(
                    "Could not serialize the RAG answer.",
                    exception
            );
        }
    }


    // ============================================================
    // 5. CHECK JOB STATE AND CANCELLATION
    // ============================================================

    /**
     * Stops processing when the latest database state is no longer RUNNING.
     */
    private boolean stopIfNotRunning(AiJob originalJob) {

        AiJob currentJob = aiJobService.getJob(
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
                        "RAG question job {} acknowledged cancellation.",
                        originalJob.getId()
                );

            } catch (AiJobLeaseLostException exception) {

                log.warn(
                        "RAG question job {} could not acknowledge cancellation "
                                + "because lease ownership was lost.",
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
                    "Could not inspect cancellation state for RAG question job {}.",
                    job.getId(),
                    exception
            );

            return false;
        }
    }


    // ============================================================
    // 6. UPDATE JOB PROGRESS
    // ============================================================

    private boolean updateProgress(
            AiJob job,
            Lease lease,
            int progress,
            String message
    ) {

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
    // 7. HANDLE PROCESSING FAILURE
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
                "RAG question processing failed for job {}.",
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
                        "Scheduled RAG question retry for job {} at {}.",
                        jobId,
                        retryAt
                );

            } else {

                log.warn(
                        "RAG question job {} reached a terminal failure.",
                        jobId
                );
            }

        } catch (AiJobLeaseLostException exceptionDuringHandling) {

            log.warn(
                    "Skipping failure update for RAG question job {} "
                            + "because its lease was lost.",
                    jobId,
                    exceptionDuringHandling
            );

        } catch (Exception handlingException) {

            log.error(
                    "Failed to update RAG question failure state for job {}.",
                    jobId,
                    handlingException
            );
        }
    }


    // ============================================================
    // 8. RETRY DELAY
    // ============================================================

    /**
     * Exponential backoff:
     *
     * Attempt 1: 5 seconds
     * Attempt 2: 10 seconds
     * Attempt 3: 20 seconds
     * Attempt 4: 40 seconds
     * Attempt 5+: 60 seconds
     */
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


    // ============================================================
    // 9. QUESTION PARAMETER RECORD
    // ============================================================

    private record QuestionParameters(
            String question,
            List<UUID> objectIds,
            int topK,
            DocumentSourceType sourceType
    ) {
    }
}