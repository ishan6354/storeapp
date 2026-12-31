package com.stranger.application.ai.service;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.authentication.repository.UserRepository;
import com.stranger.application.service.FileSignatureDetector;
import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.repository.AiJobRepository;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.ai.validation.DocumentIndexingValidator;
import com.stranger.application.domain.ObjectStatus;

import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.AiJobNotFoundException;
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;

import com.stranger.application.repository.StoredObjectRepository;

import com.stranger.application.websocket.dto.AiJobProgressEvent;
import com.stranger.application.websocket.dto.AiJobProgressEventType;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;


/**
 * Central business-logic service for StoreApp AI jobs.
 *
 * This service manages the lifecycle of AI operations.
 *
 * Supported integrations:
 *
 * 1. Vision-Language Model.
 * 2. Retrieval-Augmented Generation.
 * 3. Stable Diffusion.
 *
 * RESPONSIBILITIES:
 *
 * - Create AI jobs.
 * - Validate input object ownership.
 * - Retrieve jobs belonging to users.
 * - List paginated job history.
 * - Cancel jobs.
 * - Start processing.
 * - Update progress.
 * - Complete jobs.
 * - Record failures.
 * - Schedule retries.
 * - Publish AI job lifecycle notifications.
 *
 * Actual AI inference will be performed by separate workers
 * communicating with the local model services.
 */
@Service
@RequiredArgsConstructor
public class AiJobService {


    // ============================================================
    // CONFIGURATION
    // ============================================================

    // Default maximum number of processing attempts.
    private static final int DEFAULT_MAX_ATTEMPTS = 3;

    // Prevent excessively large job-history queries.
    private static final int MAX_PAGE_SIZE = 100;

    // Public operations subject to per-user admission control.
    private static final List<AiJobType> PUBLIC_JOB_TYPES = List.of(
            AiJobType.DOCUMENT_INDEXING,
            AiJobType.RAG_QUESTION,
            AiJobType.IMAGE_GENERATION
    );

    // Jobs occupying a user's active-job capacity.
    private static final List<AiJobStatus> ACTIVE_JOB_STATUSES = List.of(
            AiJobStatus.QUEUED,
            AiJobStatus.RUNNING,
            AiJobStatus.CANCELLING
    );


    // ============================================================
    // DEPENDENCIES
    // ============================================================

    // Handles persistence of AI job records.
    private final AiJobRepository aiJobRepository;

    // Reuses StoreApp's existing object metadata and ownership checks.
    private final StoredObjectRepository objectRepository;
    
    // Persists RAG indexing manifests alongside their AI jobs.
    private final DocumentIndexVersionRepository documentIndexVersionRepository;

    // Publishes application events for AI job lifecycle notifications.
    private final ApplicationEventPublisher eventPublisher;

    // Validates document-specific requirements before indexing jobs are created.
    private final DocumentIndexingValidator documentIndexingValidator;

    // Locks user rows to serialize AI job admission across coordinators.
    private final UserRepository userRepository;

    // Checks whether the RAG API has its required shared-token configuration.
    private final RagClient ragClient;

    /**
     * Maximum time a worker can hold a job without renewing its lease.
     */
    /**
     * Maximum time a worker can hold a job without renewing its lease.
     *
     * The initial value also supports tests that construct AiJobService
     * directly instead of letting Spring inject its configuration.
     */
    @Value("${storeapp.ai.jobs.lease-duration-seconds:120}")
    private long aiJobLeaseDurationSeconds = 120L;

    @Value("${storeapp.ai.jobs.admission.max-active-public-jobs:5}")
    private int maxActivePublicJobs = 5;

    @Value("${storeapp.rag.cleanup.enabled:true}")
    private boolean ragCleanupEnabled = true;

    // Maximum number of abandoned jobs recovered in one transaction.
    private static final int MAX_AI_JOB_RECOVERY_BATCH_SIZE = 100;


    // ============================================================
    // 1. CREATE AI JOB
    // ============================================================

    /**
     * Creates a new AI processing job.
     *
     * The job starts in QUEUED status.
     *
     * Input validation:
     *
     * IMAGE_ANALYSIS:
     * Requires an ACTIVE image object owned by the user.
     *
     * DOCUMENT_INDEXING:
     * Requires an ACTIVE document object owned by the user.
     *
     * RAG_QUESTION:
     * Uses the user's previously indexed documents.
     *
     * IMAGE_GENERATION:
     * Does not require an input object.
     *
     * @param ownerId authenticated user's ID
     * @param jobType requested AI operation
     * @param inputObjectId optional input object ID
     * @param requestPayload serialized operation parameters
     * @return newly created AI job
     */
    @Transactional
    public AiJob createJob(
            UUID ownerId,
            AiJobType jobType,
            UUID inputObjectId,
            String requestPayload
    ) {
        return createJob(
                ownerId,
                jobType,
                inputObjectId,
                requestPayload,
                false
        );
    }


    /**
     * Creates an image-analysis job for the internal backend pipeline.
     *
     * This method is called by backend upload-processing services,
     * never by the public AI job controller.
     */
    @Transactional
    public AiJob createInternalImageAnalysisJob(
            UUID ownerId,
            UUID inputObjectId
    ) {
        return createJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                inputObjectId,
                "{}",
                true
        );
    }

    /**
     * Activates a successfully uploaded local object and queues
     * VLM analysis when the uploaded object is an image.
     *
     * Both operations occur in one database transaction:
     *
     * 1. Lock the object.
     * 2. Verify that it is still UPLOADING.
     * 3. Mark it ACTIVE.
     * 4. Create IMAGE_ANALYSIS when it is an image.
     *
     * This prevents an ACTIVE image from being committed without
     * its corresponding internal analysis job.
     */
    @Transactional
    public StoredObject activateLocalUploadAndQueueImageAnalysis(
            UUID ownerId,
            UUID objectId,
            String checksum
    ) {

        if (ownerId == null || objectId == null) {
            throw new InvalidRequestException(
                    "Object owner and ID are required."
            );
        }

        StoredObject object = objectRepository
                .findForAiJobCreation(objectId, ownerId)
                .orElseThrow(() ->
                        new ObjectNotFoundException(objectId)
                );

        if (object.getStatus() != ObjectStatus.UPLOADING) {
            throw new ObjectStateConflictException(
                    "Object is not in UPLOADING state."
            );
        }

        // Activate the object only after its physical upload succeeds.
        object.markActive(checksum);

        StoredObject activatedObject =
                objectRepository.saveAndFlush(object);

        // Only images enter the internal VLM pipeline.
        String contentType = activatedObject.getContentType();

        if (FileSignatureDetector.isVlmSupportedImage(contentType)) {

            createInternalImageAnalysisJob(ownerId, objectId);
        }

        return activatedObject;
    }



    /**
     * Queues internal VLM analysis for an already ACTIVE object.
     *
     * Used by distributed multipart completion.
     *
     * The object is locked and revalidated before the job is created.
     * The caller's transaction ensures that job creation commits
     * together with multipart upload completion.
     */
    @Transactional
    public void queueImageAnalysisForActiveObject(
            UUID ownerId,
            UUID objectId
    ) {

        if (ownerId == null || objectId == null) {
            throw new InvalidRequestException(
                    "Object owner and ID are required."
            );
        }

        StoredObject object = objectRepository
                .findForAiJobCreation(objectId, ownerId)
                .orElseThrow(() ->
                        new ObjectNotFoundException(objectId)
                );

        if (object.getStatus() != ObjectStatus.ACTIVE) {
            throw new ObjectStateConflictException(
                    "Image analysis requires an ACTIVE object."
            );
        }

        String contentType = object.getContentType();

        // Do not send documents or other files to the VLM.
        if (!FileSignatureDetector.isVlmSupportedImage(contentType)) {
            return;
        }

        createInternalImageAnalysisJob(ownerId, objectId);
    }


    /**
     * Shared job creation implementation.
     *
     * Both public and internal creation use the same ownership,
     * object-status, and input validation.
     */
    private AiJob createJob(
            UUID ownerId,
            AiJobType jobType,
            UUID inputObjectId,
            String requestPayload,
            boolean internalPipeline
    ) {

        // --------------------------------------------------------
        // STEP 1: VALIDATE REQUEST IDENTIFIERS
        // --------------------------------------------------------

        if (ownerId == null) {

            throw new InvalidRequestException(
                    "AI job owner is required."
            );
        }

        if (jobType == null) {

            throw new InvalidRequestException(
                    "AI job type is required."
            );
        }

        // Internal pipeline jobs cannot be requested through the public API.
        // Only backend pipeline methods may create internal jobs.
        if (jobType.isInternal() && !internalPipeline) {

            throw new InvalidRequestException(
                    "This AI operation is not available through the public API."
            );
        }

// Internal creation methods must not create public job types.
        if (internalPipeline && !jobType.isInternal()) {

            throw new InvalidRequestException(
                    "Internal pipeline creation requires an internal job type."
            );
        }

        // Indexing must not be accepted unless both indexing and cleanup
// can be processed safely.
        if (jobType == AiJobType.DOCUMENT_INDEXING
                || jobType == AiJobType.IMAGE_INDEXING) {

            requireRagIndexingAvailable();
        }


        // --------------------------------------------------------
        // STEP 2: VALIDATE REQUIRED INPUT OBJECTS
        // --------------------------------------------------------

        if (requiresInputObject(jobType) && inputObjectId == null) {

            throw new InvalidRequestException(
                    "This AI operation requires an input object."
            );
        }


        /*
         * If an input object was provided, verify:
         *
         * 1. It exists.
         * 2. It belongs to the requesting user.
         * 3. Its status is ACTIVE.
         *
         * This prevents users from submitting another user's
         * file to an AI model.
         */
        StoredObject inputObject = null;

        if (inputObjectId != null) {

            /*
             * Lock the input object while creating the AI job.
             *
             * Object deletion uses the same object-row lock.
             * Therefore, job creation and object deletion cannot
             * pass their lifecycle checks concurrently.
             */
            inputObject = objectRepository
                    .findForAiJobCreation(
                            inputObjectId,
                            ownerId
                    )
                    .filter(object ->
                            object.getStatus() == ObjectStatus.ACTIVE
                    )
                    .orElseThrow(() ->
                            new ObjectNotFoundException(inputObjectId)
                    );

            // IMAGE_ANALYSIS and IMAGE_INDEXING must receive an image.
            if (jobType == AiJobType.IMAGE_ANALYSIS
                    || jobType == AiJobType.IMAGE_INDEXING) {

                String contentType = inputObject.getContentType();

                if (!FileSignatureDetector.isVlmSupportedImage(contentType)) {

                    throw new InvalidRequestException(
                            jobType + " requires an image file."
                    );
                }
            }

            // DOCUMENT_INDEXING must receive a supported document.
            else if (jobType == AiJobType.DOCUMENT_INDEXING) {

                documentIndexingValidator.validate(inputObject);
            }

        }


        // --------------------------------------------------------
        // STEP 2.5: ENFORCE PER-USER PUBLIC JOB ADMISSION
        // --------------------------------------------------------

        if (!internalPipeline) {

            /*
             * Serialize admissions for this user across all coordinators.
             *
             * The lock remains held until the surrounding transaction
             * commits or rolls back.
             */
            userRepository.findByIdForUpdate(ownerId)
                    .orElseThrow(() ->
                            new InvalidRequestException(
                                    "AI job owner does not exist."
                            )
                    );

            long activePublicJobs =
                    aiJobRepository.countActiveJobsByOwnerId(
                            ownerId,
                            PUBLIC_JOB_TYPES,
                            ACTIVE_JOB_STATUSES
                    );

            if (activePublicJobs >= maxActivePublicJobs) {

                throw new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "You have reached the maximum number of active AI jobs. "
                                + "Wait for an existing job to finish before "
                                + "submitting another."
                );
            }
        }




        // --------------------------------------------------------
        // STEP 3: CREATE THE AI JOB ENTITY
        // --------------------------------------------------------

        AiJob aiJob = new AiJob(
                ownerId,
                jobType,
                inputObjectId,
                requestPayload,
                DEFAULT_MAX_ATTEMPTS
        );


        // --------------------------------------------------------
        // STEP 4: PERSIST THE JOB
        // --------------------------------------------------------

        AiJob savedJob = aiJobRepository.save(aiJob);
        // --------------------------------------------------------
// STEP 5: CREATE THE RAG INDEXING MANIFEST
// --------------------------------------------------------

        if (jobType == AiJobType.DOCUMENT_INDEXING
                || jobType == AiJobType.IMAGE_INDEXING) {

            if (inputObject == null) {
                throw new IllegalStateException(
                        "Indexing requires an input object."
                );
            }

            String checksum = inputObject.getChecksumSha256();

            if (checksum == null
                    || !checksum.matches("[0-9a-fA-F]{64}")) {

                throw new InvalidRequestException(
                        "Stored object must have a valid SHA-256 checksum."
                );
            }

            DocumentSourceType sourceType =
                    jobType == AiJobType.IMAGE_INDEXING
                            ? DocumentSourceType.IMAGE
                            : DocumentSourceType.DOCUMENT;

            DocumentIndexVersion indexVersion =
                    new DocumentIndexVersion(
                            ownerId,
                            inputObjectId,
                            savedJob.getId(),
                            checksum,
                            sourceType
                    );

            documentIndexVersionRepository.save(indexVersion);
        }



        // --------------------------------------------------------
        // STEP 5: REGISTER THE QUEUED NOTIFICATION
        // --------------------------------------------------------

        // The event listener publishes this notification after commit.
        publishProgressEvent(
                savedJob,
                AiJobProgressEventType.JOB_QUEUED
        );

        return savedJob;
    }

    // ============================================================
    // 2. DETERMINE WHETHER AN INPUT OBJECT IS REQUIRED
    // ============================================================

    /**
     * Determines which operations require an existing input object.
     */
    private boolean requiresInputObject(AiJobType jobType) {

        return jobType == AiJobType.IMAGE_ANALYSIS
                || jobType == AiJobType.IMAGE_INDEXING
                || jobType == AiJobType.DOCUMENT_INDEXING;
    }


    // ============================================================
    // 3. RETRIEVE AN AI JOB
    // ============================================================

    /**
     * Retrieves a job only when it belongs to the requesting user.
     *
     * @param jobId requested job ID
     * @param ownerId authenticated user's ID
     * @return matching AI job
     */
    @Transactional(readOnly = true)
    public AiJob getJob(
            UUID jobId,
            UUID ownerId
    ) {

        validateIdentifiers(jobId, ownerId);

        AiJob job = aiJobRepository
                .findByIdAndOwnerId(jobId, ownerId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );

        // Internal pipeline jobs must appear nonexistent to clients.
        if (job.getJobType().isInternal()) {

            throw new AiJobNotFoundException(jobId);
        }

        return job;
    }


    /**
     * Retrieves an owned job for backend worker processing.
     *
     * Unlike public getJob(), this method permits internal pipeline jobs.
     * It is not exposed through a REST endpoint.
     */
    @Transactional(readOnly = true)
    public AiJob getJobForWorker(
            UUID jobId,
            UUID ownerId
    ) {

        validateIdentifiers(jobId, ownerId);

        return aiJobRepository
                .findByIdAndOwnerId(jobId, ownerId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );
    }

    /**
     * Retrieves and validates authoritative image metadata for indexing.
     *
     * This method reads PostgreSQL metadata only. It never downloads
     * or accesses the original image contents.
     */
    @Transactional(readOnly = true)
    public StoredObject getActiveImageForIndexing(
            UUID ownerId,
            UUID objectId
    ) {

        if (ownerId == null || objectId == null) {
            throw new InvalidRequestException(
                    "Image owner ID and object ID are required."
            );
        }

        StoredObject image = objectRepository
                .findByIdAndOwnerIdAndStatus(
                        objectId,
                        ownerId,
                        ObjectStatus.ACTIVE
                )
                .orElseThrow(() ->
                        new ObjectNotFoundException(objectId)
                );

        String contentType = image.getContentType();

        if (!FileSignatureDetector.isVlmSupportedImage(contentType)) {

            throw new InvalidRequestException(
                    "Image indexing requires an image object."
            );
        }

        String filename = image.getOriginalFilename();

        if (filename == null
                || filename.isBlank()
                || filename.length() > 255
                || filename.equals(".")
                || filename.equals("..")
                || filename.contains("/")
                || filename.contains("\\")
                || filename.indexOf('\0') >= 0
                || filename.indexOf('\r') >= 0
                || filename.indexOf('\n') >= 0) {

            throw new InvalidRequestException(
                    "Stored image has an invalid original filename."
            );
        }

        if (image.getSizeBytes() <= 0) {
            throw new InvalidRequestException(
                    "Stored image must have a positive size."
            );
        }

        String checksum = image.getChecksumSha256();

        if (checksum == null
                || !checksum.matches("[0-9a-fA-F]{64}")) {

            throw new InvalidRequestException(
                    "Stored image has an invalid SHA-256 checksum."
            );
        }

        return image;
    }

    /**
     * Retrieves a completed VLM description for the internal
     * image-indexing pipeline.
     *
     * This method must only be used by backend workers.
     * The description is never exposed through public APIs.
     */
    @Transactional(readOnly = true)
    public String getImageDescriptionForIndexing(
            UUID ownerId,
            UUID objectId,
            UUID sourceAnalysisJobId
    ) {

        validateIdentifiers(sourceAnalysisJobId, ownerId);

        if (objectId == null) {
            throw new InvalidRequestException(
                    "Image object ID is required."
            );
        }

        // Verify that the source image still exists and is ACTIVE.
        StoredObject sourceObject = objectRepository
                .findByIdAndOwnerIdAndStatus(
                        objectId,
                        ownerId,
                        ObjectStatus.ACTIVE
                )
                .orElseThrow(() ->
                        new ObjectNotFoundException(objectId)
                );

        String contentType = sourceObject.getContentType();

        if (!FileSignatureDetector.isVlmSupportedImage(contentType)) {

            throw new InvalidRequestException(
                    "Image indexing requires an image object."
            );
        }

        // Retrieve the parent VLM job belonging to the same owner.
        AiJob analysisJob = aiJobRepository
                .findByIdAndOwnerId(sourceAnalysisJobId, ownerId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(sourceAnalysisJobId)
                );

        // Verify the parent-child relationship.
        if (analysisJob.getJobType() != AiJobType.IMAGE_ANALYSIS
                || analysisJob.getStatus() != AiJobStatus.COMPLETED
                || !objectId.equals(analysisJob.getInputObjectId())) {

            throw new ObjectStateConflictException(
                    "The source image-analysis job is not completed "
                            + "or does not match the image."
            );
        }

        String description = analysisJob.getResultPayload();

        if (description == null || description.isBlank()) {
            throw new ObjectStateConflictException(
                    "The completed image-analysis job has no description."
            );
        }

        return description;
    }


    // ============================================================
    // 4. LIST USER'S AI JOBS
    // ============================================================

    /**
     * Retrieves paginated AI job history.
     *
     * Newest jobs appear first.
     *
     * @param ownerId authenticated user's ID
     * @param pageNumber requested page, starting at zero
     * @param pageSize maximum records per page
     * @return paginated AI jobs
     */
    @Transactional(readOnly = true)
    public Page<AiJob> listJobs(
            UUID ownerId,
            int pageNumber,
            int pageSize
    ) {

        if (ownerId == null) {

            throw new InvalidRequestException(
                    "User ID is required."
            );
        }

        // Validate pagination arguments.
        if (pageNumber < 0) {

            throw new InvalidRequestException(
                    "Page number cannot be negative."
            );
        }

        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {

            throw new InvalidRequestException(
                    "Page size must be between 1 and "
                            + MAX_PAGE_SIZE + "."
            );
        }

        // Internal image-processing jobs are not part of public job history.
        return aiJobRepository
                .findAllByOwnerIdAndJobTypeNotInOrderByCreatedAtDesc(
                        ownerId,
                        List.of(
                                AiJobType.IMAGE_ANALYSIS,
                                AiJobType.IMAGE_INDEXING
                        ),
                        PageRequest.of(pageNumber, pageSize)
                );
    }


    // ============================================================
    // 5. COUNT USER'S JOBS
    // ============================================================

    /**
     * Counts jobs belonging to a user with a particular status.
     *
     * @param ownerId authenticated user's ID
     * @param status requested job status
     * @return matching job count
     */
    @Transactional(readOnly = true)
    public long countJobs(
            UUID ownerId,
            AiJobStatus status
    ) {

        if (ownerId == null || status == null) {

            throw new InvalidRequestException(
                    "User ID and job status are required."
            );
        }

        return aiJobRepository.countByOwnerIdAndStatus(
                ownerId,
                status
        );
    }


    // ============================================================
    // 6. CANCEL AI JOB
    // ============================================================

    /**
     * Cancels a job belonging to the requesting user.
     *
     * Only QUEUED and RUNNING jobs can be cancelled.
     *
     * @param jobId AI job ID
     * @param ownerId authenticated user's ID
     * @return updated AI job
     */
    /**
     * Requests cancellation of all document-indexing jobs belonging
     * to an object that is being deleted.
     *
     * QUEUED jobs are cancelled immediately, and their manifests
     * enter the existing Qdrant cleanup lifecycle.
     *
     * RUNNING jobs transition to CANCELLING. Their workers must
     * acknowledge cancellation before cleanup can safely proceed.
     *
     * Existing CANCELLING jobs remain unchanged.
     *
     * @return true when no AI job is still running or cancelling
     */
    @Transactional
    public boolean cancelAiJobsForObject(
            UUID ownerId,
            UUID objectId
    ) {

        if (ownerId == null || objectId == null) {
            throw new IllegalArgumentException(
                    "Owner ID and object ID are required."
            );
        }

        var jobs =
                aiJobRepository
                        .findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
                                ownerId,
                                objectId,
                                List.of(
                                        AiJobType.DOCUMENT_INDEXING,
                                        AiJobType.IMAGE_INDEXING,
                                        AiJobType.IMAGE_ANALYSIS
                                )
                        );

        boolean allJobsStopped = true;

        for (AiJob job : jobs) {

            if (job.getStatus() == AiJobStatus.QUEUED) {

                // Queued jobs can be cancelled immediately.
                job.cancel();

                markDocumentIndexManifestFailedIfPresent(
                        job,
                        "AI_JOB_CANCELLED",
                        "Document indexing was cancelled because its source object is being deleted."
                );

                AiJob updatedJob = aiJobRepository.save(job);

                publishProgressEvent(
                        updatedJob,
                        AiJobProgressEventType.JOB_CANCELLED
                );

            } else if (job.getStatus() == AiJobStatus.RUNNING) {

                // A running worker must acknowledge cancellation.
                job.cancel();

                AiJob updatedJob = aiJobRepository.save(job);

                publishProgressEvent(
                        updatedJob,
                        AiJobProgressEventType.JOB_CANCELLATION_REQUESTED
                );

                allJobsStopped = false;

            } else if (job.getStatus() == AiJobStatus.CANCELLING) {

                // Wait for the existing worker or cancellation recovery.
                allJobsStopped = false;
            }
        }

        return allJobsStopped;
    }

    @Transactional
    public AiJob cancelJob(
            UUID jobId,
            UUID ownerId
    ) {

        validateIdentifiers(jobId, ownerId);

        AiJob job = aiJobRepository
                .findByIdAndOwnerIdForUpdate(jobId, ownerId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );

        // Internal pipeline jobs cannot be controlled through the public API.
        if (job.getJobType().isInternal()) {

            throw new AiJobNotFoundException(jobId);
        }

        try {

            job.cancel();

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "This AI job cannot be cancelled in its current state."
            );
        }

        if (job.getStatus() == AiJobStatus.CANCELLED) {
            markDocumentIndexManifestFailedIfPresent(
                    job,
                    "AI_JOB_CANCELLED",
                    "Document indexing was cancelled before processing started."
            );
        }

        AiJob updatedJob = aiJobRepository.save(job);

        /*
         * A queued job is cancelled immediately.
         *
         * A running job only receives a cancellation request.
         */
        AiJobProgressEventType eventType =
                updatedJob.getStatus() == AiJobStatus.CANCELLING
                        ? AiJobProgressEventType.JOB_CANCELLATION_REQUESTED
                        : AiJobProgressEventType.JOB_CANCELLED;

        publishProgressEvent(
                updatedJob,
                eventType
        );

        return updatedJob;
    }

    /**
     * Confirms that the worker has stopped processing a cancelling job.
     *
     * Only the worker holding the current unexpired lease can
     * acknowledge cancellation.
     */
    @Transactional
    public AiJob acknowledgeCancellation(
            UUID jobId,
            UUID leaseToken
    ) {

        if (jobId == null || leaseToken == null) {

            throw new AiJobLeaseLostException(
                    "Job ID and worker lease token are required."
            );
        }

        AiJob job = aiJobRepository
                .findByIdForUpdate(jobId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );

        boolean acknowledged = job.acknowledgeCancellation(
                leaseToken,
                Instant.now()
        );

        if (!acknowledged) {

            throw new AiJobLeaseLostException(
                    "Cancellation could not be acknowledged because "
                            + "the worker no longer owns a valid lease."
            );
        }

        markDocumentIndexManifestFailedIfPresent(
                job,
                "AI_JOB_CANCELLED",
                "Document indexing was cancelled."
        );

        AiJob updatedJob = aiJobRepository.save(job);

        publishProgressEvent(
                updatedJob,
                AiJobProgressEventType.JOB_CANCELLED
        );

        return updatedJob;
    }


    // ============================================================
    // 7. FIND NEXT QUEUED JOB
    // ============================================================

    /**
     * Finds the oldest AI job ready for processing.
     *
     * This will be used by the single AI worker.
     *
     * @return next available job, if present
     */
    @Transactional(readOnly = true)
    public Optional<AiJob> findNextQueuedJob() {

        return aiJobRepository
                .findFirstByStatusAndAvailableAtLessThanEqualOrderByCreatedAtAsc(
                        AiJobStatus.QUEUED,
                        Instant.now()
                );
    }


    // ============================================================
    // 8. START PROCESSING
    // ============================================================

    /**
     * Marks a queued job as RUNNING.
     *
     * Called by the AI dispatcher before invoking a model.
     *
     * @param jobId AI job ID
     * @return updated job
     */
    @Transactional
    public AiJob startJob(UUID jobId) {

        AiJob job = getJobOrThrow(jobId);

        AiJob updatedJob;

        try {

            // Transition the job from QUEUED to RUNNING.
            job.markRunning();

            updatedJob = aiJobRepository.save(job);

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job cannot be started in its current state."
            );
        }


        // Register processing-started notification.
        publishProgressEvent(
                updatedJob,
                AiJobProgressEventType.PROCESSING_STARTED
        );

        return updatedJob;
    }


    // ============================================================
    // 9. UPDATE PROCESSING PROGRESS
    // ============================================================

    /**
     * Updates the progress of a running AI job.
     *
     * Example:
     *
     * 20% - Loading model.
     * 50% - Processing image.
     * 80% - Generating response.
     *
     * @param jobId AI job ID
     * @param progressPercent progress between 0 and 100
     * @param statusMessage current processing stage
     * @return updated job
     */
    @Transactional
    public AiJob updateProgress(
            UUID jobId,
            int progressPercent,
            String statusMessage
    ) {

        if (progressPercent < 0 || progressPercent > 100) {

            throw new InvalidRequestException(
                    "Progress must be between 0 and 100."
            );
        }

        if (statusMessage != null && statusMessage.length() > 500) {

            throw new InvalidRequestException(
                    "Status message cannot exceed 500 characters."
            );
        }

        AiJob job = getJobOrThrow(jobId);

        AiJob updatedJob;

        try {

            // Update the current processing percentage and message.
            job.updateProgress(
                    progressPercent,
                    statusMessage
            );

            updatedJob = aiJobRepository.save(job);

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job is not currently running."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }


        // Register progress notification.
        publishProgressEvent(
                updatedJob,
                AiJobProgressEventType.PROGRESS_UPDATED
        );

        return updatedJob;
    }

    /**
     * Updates progress only when the caller still owns the active lease.
     *
     * The ownership check and progress update happen under the same
     * database transaction and row lock.
     */
    @Transactional
    public AiJob updateProgress(
            UUID jobId,
            UUID leaseToken,
            int progressPercent,
            String statusMessage
    ) {

        if (progressPercent < 0 || progressPercent > 100) {
            throw new InvalidRequestException(
                    "Progress must be between 0 and 100."
            );
        }

        if (statusMessage != null && statusMessage.length() > 500) {
            throw new InvalidRequestException(
                    "Status message cannot exceed 500 characters."
            );
        }

        AiJob job = getJobWithActiveLease(jobId, leaseToken);

        try {

            job.updateProgress(
                    progressPercent,
                    statusMessage
            );

            AiJob updatedJob = aiJobRepository.save(job);

            publishProgressEvent(
                    updatedJob,
                    AiJobProgressEventType.PROGRESS_UPDATED
            );

            return updatedJob;

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job is not currently running."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }
    }

    /**
     * Completes internal VLM analysis and queues image indexing
     * in one transaction.
     *
     * Lock order is deliberate:
     * 1. Read the parent job without a lock.
     * 2. Lock and validate its source object.
     * 3. Lock the parent job and verify its lease.
     *
     * This follows the same object-before-job order used by
     * object deletion.
     */
    @Transactional
    public AiJob completeImageAnalysisAndQueueIndexing(
            UUID jobId,
            UUID leaseToken,
            String description
    ) {

        if (jobId == null || leaseToken == null) {
            throw new AiJobLeaseLostException(
                    "AI job ID and lease token are required."
            );
        }

        if (description == null || description.isBlank()) {
            throw new InvalidRequestException(
                    "VLM image description cannot be empty."
            );
        }

        // --------------------------------------------------------
        // STEP 1: READ THE PARENT JOB WITHOUT LOCKING IT
        // --------------------------------------------------------

        AiJob initialJob = aiJobRepository.findById(jobId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );

        if (initialJob.getJobType() != AiJobType.IMAGE_ANALYSIS
                || initialJob.getInputObjectId() == null) {

            throw new ObjectStateConflictException(
                    "Only image-analysis jobs can queue image indexing."
            );
        }

        UUID ownerId = initialJob.getOwnerId();
        UUID inputObjectId = initialJob.getInputObjectId();

        // --------------------------------------------------------
        // STEP 2: LOCK AND VALIDATE THE SOURCE OBJECT FIRST
        // --------------------------------------------------------

        StoredObject inputObject = objectRepository
                .findForAiJobCreation(inputObjectId, ownerId)
                .filter(object ->
                        object.getStatus() == ObjectStatus.ACTIVE
                )
                .orElseThrow(() ->
                        new ObjectNotFoundException(inputObjectId)
                );

        String contentType = inputObject.getContentType();

        if (!FileSignatureDetector.isVlmSupportedImage(contentType)) {

            throw new InvalidRequestException(
                    "Image indexing requires an image file."
            );
        }

        String checksum = inputObject.getChecksumSha256();

        if (checksum == null || !checksum.matches("[0-9a-fA-F]{64}")) {
            throw new InvalidRequestException(
                    "Stored image must have a valid SHA-256 checksum."
            );
        }

        // --------------------------------------------------------
        // STEP 3: LOCK THE PARENT JOB AFTER THE OBJECT
        // --------------------------------------------------------

        AiJob job = aiJobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );

        if (job.getJobType() != AiJobType.IMAGE_ANALYSIS
                || !ownerId.equals(job.getOwnerId())
                || !inputObjectId.equals(job.getInputObjectId())) {

            throw new ObjectStateConflictException(
                    "The image-analysis job no longer matches its source."
            );
        }

        if (!job.isLeaseOwnedBy(leaseToken, Instant.now())) {
            throw new AiJobLeaseLostException(
                    "The VLM worker no longer owns this job."
            );
        }

        // --------------------------------------------------------
        // STEP 4: COMPLETE THE VLM JOB
        // --------------------------------------------------------

        try {

            job.complete(null, description);

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "Image analysis cannot be completed in its current state."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }

        AiJob completedJob = aiJobRepository.save(job);

        publishProgressEvent(
                completedJob,
                AiJobProgressEventType.JOB_COMPLETED
        );
        // --------------------------------------------------------
// STEP 5: CREATE THE INTERNAL IMAGE-INDEXING JOB
// --------------------------------------------------------

// VLM analysis is independent of RAG availability.
// Only create the indexing job when the complete RAG lifecycle
// (including Qdrant cleanup) is configured and enabled.
        if (isRagIndexingAvailable()) {

            String childRequestPayload =
                    "{\"sourceAnalysisJobId\":\"" + jobId + "\"}";

            createJob(
                    ownerId,
                    AiJobType.IMAGE_INDEXING,
                    inputObjectId,
                    childRequestPayload,
                    true
            );
        }

        return completedJob;
    }

    /**
     * Completes a job only when the caller still owns its active lease.
     *
     * A stale worker cannot overwrite the result of a newer worker.
     */
    @Transactional
    public AiJob completeJob(
            UUID jobId,
            UUID leaseToken,
            UUID outputObjectId,
            String resultPayload
    ) {

        AiJob job = getJobWithActiveLease(jobId, leaseToken);

        if (job.getJobType() == AiJobType.IMAGE_GENERATION
                && outputObjectId == null) {

            throw new InvalidRequestException(
                    "Image generation requires an output object."
            );
        }

        if (outputObjectId != null) {

            objectRepository.findByIdAndOwnerIdAndStatus(
                    outputObjectId,
                    job.getOwnerId(),
                    ObjectStatus.ACTIVE
            ).orElseThrow(() ->
                    new ObjectNotFoundException(outputObjectId)
            );
        }

        try {

            job.complete(
                    outputObjectId,
                    resultPayload
            );

            AiJob updatedJob = aiJobRepository.save(job);

            publishProgressEvent(
                    updatedJob,
                    AiJobProgressEventType.JOB_COMPLETED
            );

            return updatedJob;

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job cannot be completed in its current state."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }
    }

    /**
     * Records a processing failure and optionally schedules a retry.
     *
     * Both transitions occur within one transaction.
     *
     * The worker must still own the active lease when this operation begins.
     *
     * @param jobId AI job identifier
     * @param leaseToken current ownership token
     * @param errorCode machine-readable error code
     * @param errorMessage sanitized error message
     * @param retryAt optional retry timestamp; null means no retry
     * @return updated job
     */
    @Transactional
    public AiJob failJobAndMaybeScheduleRetry(
            UUID jobId,
            UUID leaseToken,
            String errorCode,
            String errorMessage,
            Instant retryAt
    ) {

        if (errorCode != null && errorCode.length() > 100) {
            throw new InvalidRequestException(
                    "Error code cannot exceed 100 characters."
            );
        }

        if (errorMessage != null && errorMessage.length() > 1000) {
            throw new InvalidRequestException(
                    "Error message cannot exceed 1000 characters."
            );
        }

        AiJob job = getJobWithActiveLease(jobId, leaseToken);

        try {

            // First transition: RUNNING -> FAILED.
            job.fail(
                    errorCode,
                    errorMessage
            );

            publishProgressEvent(
                    job,
                    AiJobProgressEventType.JOB_FAILED
            );

            /*
             * Retry only if:
             * - A retry timestamp was supplied.
             * - The job has remaining attempts.
             */
            if (retryAt != null
                    && job.getAttemptCount() < job.getMaxAttempts()) {

                // Second transition: FAILED -> QUEUED.
                job.scheduleRetry(retryAt);

                AiJob updatedJob = aiJobRepository.save(job);

                publishProgressEvent(
                        updatedJob,
                        AiJobProgressEventType.RETRY_SCHEDULED
                );

                return updatedJob;
            }

            markDocumentIndexManifestFailed(
                    job,
                    errorCode,
                    errorMessage
            );

            return aiJobRepository.save(job);

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job cannot be marked as failed or retried."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }
    }

    /**
     * Retrieves a job under a database write lock and verifies lease ownership.
     *
     * Any worker with an expired, invalidated, or outdated token is rejected.
     *
     * @param jobId AI job identifier
     * @param leaseToken worker ownership token
     * @return locked job belonging to the current lease owner
     */
    /**
     * Defers image generation when the Stable Diffusion generator
     * is temporarily occupied.
     *
     * This is not a failed inference attempt. The consumed attempt
     * is restored by the domain operation.
     *
     * The active lease is validated under a database row lock.
     */
    @Transactional
    public AiJob deferImageGenerationForGeneratorBusy(
            UUID jobId,
            UUID leaseToken,
            Instant availableAt
    ) {

        AiJob job = getJobWithActiveLease(jobId, leaseToken);

        if (job.getJobType() != AiJobType.IMAGE_GENERATION) {
            throw new ObjectStateConflictException(
                    "Only image generation jobs can be deferred for generator capacity."
            );
        }

        try {

            job.deferBeforeInference(
                    availableAt,
                    "Waiting for Stable Diffusion capacity."
            );

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job cannot be deferred in its current state."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }

        AiJob updatedJob = aiJobRepository.save(job);

        // Reuse the existing queue notification contract.
        publishProgressEvent(
                updatedJob,
                AiJobProgressEventType.RETRY_SCHEDULED
        );

        return updatedJob;
    }

    private AiJob getJobWithActiveLease(
            UUID jobId,
            UUID leaseToken
    ) {

        if (jobId == null || leaseToken == null) {
            throw new AiJobLeaseLostException(
                    "AI job ID and lease token are required."
            );
        }

        AiJob job = aiJobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );

        if (!job.isLeaseOwnedBy(leaseToken, Instant.now())) {

            throw new AiJobLeaseLostException(
                    "Worker no longer owns the lease for AI job " + jobId
            );
        }

        return job;
    }


    // ============================================================
    // 10. COMPLETE AI JOB
    // ============================================================

    /**
     * Marks a running job as successfully completed.
     *
     * If an output object ID is supplied, it must belong to
     * the same user and be ACTIVE.
     *
     * IMAGE_GENERATION must produce a stored output object.
     *
     * @param jobId AI job ID
     * @param outputObjectId generated StoreApp object ID
     * @param resultPayload textual or structured AI result
     * @return completed job
     */
    @Transactional
    public AiJob completeJob(
            UUID jobId,
            UUID outputObjectId,
            String resultPayload
    ) {

        AiJob job = getJobOrThrow(jobId);

        // Image generation must produce an actual stored output object.
        if (job.getJobType() == AiJobType.IMAGE_GENERATION
                && outputObjectId == null) {

            throw new InvalidRequestException(
                    "Image generation requires an output object."
            );
        }

        // Validate ownership of the generated object.
        if (outputObjectId != null) {

            objectRepository.findByIdAndOwnerIdAndStatus(
                    outputObjectId,
                    job.getOwnerId(),
                    ObjectStatus.ACTIVE
            ).orElseThrow(() ->
                    new ObjectNotFoundException(outputObjectId)
            );
        }

        AiJob updatedJob;

        try {

            // Mark the job as successfully completed.
            job.complete(
                    outputObjectId,
                    resultPayload
            );

            updatedJob = aiJobRepository.save(job);

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job cannot be completed in its current state."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }


        // Register completion notification.
        publishProgressEvent(
                updatedJob,
                AiJobProgressEventType.JOB_COMPLETED
        );

        return updatedJob;
    }


    // ============================================================
    // 11. MARK AI JOB AS FAILED
    // ============================================================

    /**
     * Records a failed processing attempt.
     *
     * This does not automatically retry the job.
     * Retry scheduling is handled separately.
     *
     * @param jobId AI job ID
     * @param errorCode machine-readable error identifier
     * @param errorMessage sanitized error message
     * @return failed job
     */
    @Transactional
    public AiJob failJob(
            UUID jobId,
            String errorCode,
            String errorMessage
    ) {

        if (errorCode != null && errorCode.length() > 100) {

            throw new InvalidRequestException(
                    "Error code cannot exceed 100 characters."
            );
        }

        if (errorMessage != null && errorMessage.length() > 1000) {

            throw new InvalidRequestException(
                    "Error message cannot exceed 1000 characters."
            );
        }

        AiJob job = getJobOrThrow(jobId);

        AiJob updatedJob;

        try {

            // Record the failure information on the job.
            job.fail(
                    errorCode,
                    errorMessage
            );

            markDocumentIndexManifestFailed(
                    job,
                    errorCode,
                    errorMessage
            );

            updatedJob = aiJobRepository.save(job);

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job cannot be marked as failed in its current state."
            );
        }


        // Register failure notification.
        publishProgressEvent(
                updatedJob,
                AiJobProgressEventType.JOB_FAILED
        );

        return updatedJob;
    }


    // ============================================================
    // 12. SCHEDULE RETRY
    // ============================================================

    /**
     * Schedules another processing attempt after failure.
     *
     * The job returns to QUEUED status.
     *
     * The worker can retrieve it once availableAt is reached.
     *
     * @param jobId AI job ID
     * @param retryAt earliest retry time
     * @return updated job
     */
    @Transactional
    public AiJob scheduleRetry(
            UUID jobId,
            Instant retryAt
    ) {

        if (retryAt == null) {

            throw new InvalidRequestException(
                    "Retry timestamp is required."
            );
        }

        AiJob job = getJobOrThrow(jobId);

        AiJob updatedJob;

        try {

            // Return the failed job to QUEUED with its new retry time.
            job.scheduleRetry(retryAt);

            updatedJob = aiJobRepository.save(job);

        } catch (IllegalStateException exception) {

            throw new ObjectStateConflictException(
                    "AI job cannot be retried in its current state."
            );

        } catch (IllegalArgumentException exception) {

            throw new InvalidRequestException(
                    exception.getMessage()
            );
        }


        // Register retry-scheduled notification.
        publishProgressEvent(
                updatedJob,
                AiJobProgressEventType.RETRY_SCHEDULED
        );

        return updatedJob;
    }


    // ============================================================
    // 13. INTERNAL JOB RETRIEVAL
    // ============================================================

    /**
     * Retrieves a job for internal worker operations.
     *
     * This method is not intended for direct controller exposure.
     *
     * @param jobId AI job ID
     * @return matching AI job
     */
    private AiJob getJobOrThrow(UUID jobId) {

        if (jobId == null) {

            throw new InvalidRequestException(
                    "AI job ID is required."
            );
        }

        return aiJobRepository.findById(jobId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );
    }


    // ============================================================
    // 14. USER-OWNED JOB RETRIEVAL
    // ============================================================

    /**
     * Retrieves a job only when it belongs to the specified user.
     */
    private AiJob getOwnedJob(
            UUID jobId,
            UUID ownerId
    ) {

        validateIdentifiers(jobId, ownerId);

        return aiJobRepository
                .findByIdAndOwnerId(jobId, ownerId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );
    }


    // ============================================================
    // 15. VALIDATE IDENTIFIERS
    // ============================================================

    private void validateIdentifiers(
            UUID jobId,
            UUID ownerId
    ) {

        if (jobId == null || ownerId == null) {

            throw new InvalidRequestException(
                    "AI job ID and owner ID are required."
            );
        }
    }


    // ============================================================
    // 16. PUBLISH AI JOB PROGRESS EVENTS
    // ============================================================

    /**
     * Registers an AI job progress event with Spring.
     *
     * AiJobProgressEventListener receives this event after the
     * current database transaction commits successfully.
     *
     * The listener then publishes it through Redis Pub/Sub.
     *
     * @param job updated AI job
     * @param eventType lifecycle event type
     */
    private void publishProgressEvent(
            AiJob job,
            AiJobProgressEventType eventType
    ) {

        // Build an immutable event from the updated job state.
        AiJobProgressEvent event = AiJobProgressEvent.from(
                job,
                eventType
        );

        // Register the event with Spring's application event system.
        eventPublisher.publishEvent(event);
    }

    // ============================================================
    // FIND NEXT QUEUED JOB BY TYPE
    // ============================================================

    /**
     * Retrieves the oldest available job matching the requested type.
     *
     * This prevents one AI worker from accidentally picking up
     * jobs belonging to another AI integration.
     *
     * @param jobType type of job this worker supports
     * @return next available matching job
     */
    @Transactional(readOnly = true)
    public Optional<AiJob> findNextQueuedJob(AiJobType jobType) {

        if (jobType == null) {
            throw new InvalidRequestException(
                    "AI job type is required."
            );
        }

        return aiJobRepository
                .findFirstByJobTypeAndStatusAndAvailableAtLessThanEqualOrderByCreatedAtAsc(
                        jobType,
                        AiJobStatus.QUEUED,
                        Instant.now()
                );
    }

    // ============================================================
// ATOMICALLY CLAIM NEXT QUEUED JOB
// ============================================================

    /**
     * Retrieves and starts the next available job of a specific type.
     *
     * The repository locks the selected PostgreSQL row using
     * FOR UPDATE SKIP LOCKED.
     *
     * This prevents multiple StoreApp instances from claiming
     * the same job simultaneously.
     *
     * The database lock is released when this transaction commits.
     *
     * @param jobType type of job supported by this worker
     * @return claimed and running job, if one exists
     */
    @Transactional
    public Optional<AiJob> claimNextQueuedJob(AiJobType jobType) {

        // A non-positive duration would create an invalid lease.
        if (aiJobLeaseDurationSeconds <= 0) {
            throw new IllegalStateException(
                    "AI job lease duration must be greater than zero."
            );
        }

        // Use one timestamp for both the database query and lease calculation.
        Instant claimTime = Instant.now();

        return aiJobRepository.claimNextAvailableJob(
                jobType.name(),
                AiJobStatus.QUEUED.name(),
                claimTime
        ).map(job -> {

            // Give this particular claim a unique ownership token.
            UUID leaseToken = UUID.randomUUID();

            // The worker must renew this lease before it expires.
            Instant leaseExpiresAt = claimTime.plusSeconds(
                    aiJobLeaseDurationSeconds
            );

            // Transition the job to RUNNING and attach its lease.
            job.markRunning(leaseToken, leaseExpiresAt);

            // Persist the status and lease within the same transaction.
            AiJob claimedJob = aiJobRepository.save(job);

            publishProgressEvent(
                    claimedJob,
                    AiJobProgressEventType.PROCESSING_STARTED
            );

            /*
             * IMPORTANT:
             * Keep your existing PROCESSING_STARTED event publication here.
             * Do not remove or change its event type or payload.
             */

            return claimedJob;
        });
    }

    /**
     * Renews the lease belonging to the worker currently processing a job.
     *
     * A lease can only be renewed when:
     * 1. The job is still RUNNING.
     * 2. The supplied token matches the job's current lease token.
     * 3. The existing lease has not expired.
     *
     * @param jobId the AI job identifier
     * @param leaseToken the token assigned when the job was claimed
     * @return true when the lease was successfully renewed
     */
    /**
     * Renews the lease belonging to the worker currently processing a job.
     *
     * The database row is locked while ownership is checked and the
     * lease expiration is updated.
     *
     * @param jobId AI job identifier
     * @param leaseToken ownership token assigned during claiming
     * @return true if the lease was successfully renewed
     */
    @Transactional
    public boolean renewLease(UUID jobId, UUID leaseToken) {

        if (jobId == null || leaseToken == null) {
            return false;
        }

        if (aiJobLeaseDurationSeconds <= 0) {
            throw new IllegalStateException(
                    "AI job lease duration must be greater than zero."
            );
        }

        Instant now = Instant.now();

        Optional<AiJob> optionalJob =
                aiJobRepository.findByIdForUpdate(jobId);

        if (optionalJob.isEmpty()) {
            return false;
        }

        AiJob job = optionalJob.get();

        Instant newLeaseExpiresAt = now.plusSeconds(
                aiJobLeaseDurationSeconds
        );

        boolean renewed = job.renewLease(
                leaseToken,
                now,
                newLeaseExpiresAt
        );

        if (!renewed) {
            return false;
        }

        aiJobRepository.save(job);

        return true;
    }

    // ============================================================
// 15. RECOVER EXPIRED AI JOB LEASES
// ============================================================

    /**
     * Recovers jobs abandoned by crashed or disconnected workers.
     *
     * Processing:
     *
     * 1. Retrieve expired RUNNING jobs under PostgreSQL row locks.
     * 2. Verify that their leases are still expired.
     * 3. Mark the abandoned attempt as FAILED.
     * 4. Schedule another attempt if attempts remain.
     * 5. Leave exhausted jobs permanently FAILED.
     *
     * All recovered job transitions happen in one transaction.
     *
     * @param batchSize maximum number of jobs to recover
     * @return number of recovered jobs
     */
    @Transactional
    public int recoverExpiredRunningJobs(int batchSize) {

        // Prevent invalid or excessively large recovery batches.
        if (batchSize < 1
                || batchSize > MAX_AI_JOB_RECOVERY_BATCH_SIZE) {

            throw new IllegalArgumentException(
                    "AI job recovery batch size must be between 1 and "
                            + MAX_AI_JOB_RECOVERY_BATCH_SIZE + "."
            );
        }

        // Use one consistent timestamp for this recovery operation.
        Instant recoveryTime = Instant.now();

        /*
         * PostgreSQL locks the selected rows.
         *
         * Another recovery instance will skip rows already locked
         * by this transaction.
         */
        var expiredJobs = aiJobRepository.findExpiredRunningJobsForUpdate(
                AiJobStatus.RUNNING.name(),
                recoveryTime,
                batchSize
        );

        int recoveredCount = 0;

        for (AiJob job : expiredJobs) {

            /*
             * Recheck the entity state after acquiring the lock.
             *
             * A missing lease is treated as abandoned because an
             * active worker must possess a valid lease to continue.
             */
            if (job.getStatus() != AiJobStatus.RUNNING) {
                continue;
            }

            Instant leaseExpiresAt = job.getLeaseExpiresAt();

            if (leaseExpiresAt != null
                    && leaseExpiresAt.isAfter(recoveryTime)) {

                continue;
            }

            logAiJobRecovery(job, recoveryTime);

            // ----------------------------------------------------
            // STEP 1: MARK THE ABANDONED ATTEMPT AS FAILED
            // ----------------------------------------------------

            job.fail(
                    "AI_WORKER_LEASE_EXPIRED",
                    "The AI worker lease expired before processing completed."
            );

            /*
             * Publish the failure notification.
             *
             * The event contains the FAILED state before any retry
             * transition is applied.
             */
            publishProgressEvent(
                    job,
                    AiJobProgressEventType.JOB_FAILED
            );

            // ----------------------------------------------------
            // STEP 2: CHECK WHETHER ANOTHER ATTEMPT IS AVAILABLE
            // ----------------------------------------------------

            if (job.getAttemptCount() < job.getMaxAttempts()) {

                long retryDelaySeconds = calculateRecoveryRetryDelay(
                        job.getAttemptCount()
                );

                Instant retryAt = recoveryTime.plusSeconds(
                        retryDelaySeconds
                );

                // ------------------------------------------------
                // STEP 3: SCHEDULE THE NEXT ATTEMPT
                // ------------------------------------------------

                job.scheduleRetry(retryAt);

                publishProgressEvent(
                        job,
                        AiJobProgressEventType.RETRY_SCHEDULED
                );

            }

            /*
             * If attempts are exhausted, the job remains FAILED.
             *
             * save() executes inside the same transaction as the
             * row-locking query.
             */
            if (job.getAttemptCount() >= job.getMaxAttempts()) {
                markDocumentIndexManifestFailed(
                        job,
                        "AI_WORKER_LEASE_EXPIRED",
                        "The AI worker lease expired and no indexing attempts remain."
                );
            }

            aiJobRepository.save(job);

            recoveredCount++;

        }

        return recoveredCount;
    }

    /**
     * Recovers cancellation requests abandoned by expired workers.
     *
     * Unlike normal job recovery, these jobs are never retried.
     *
     * Only the expired worker's database ownership is invalidated.
     */
    @Transactional
    public int recoverExpiredCancellations(int batchSize) {

        if (batchSize < 1
                || batchSize > MAX_AI_JOB_RECOVERY_BATCH_SIZE) {

            throw new IllegalArgumentException(
                    "AI cancellation recovery batch size must be between 1 and "
                            + MAX_AI_JOB_RECOVERY_BATCH_SIZE + "."
            );
        }

        Instant recoveryTime = Instant.now();

        var expiredJobs =
                aiJobRepository.findExpiredCancellingJobsForUpdate(
                        AiJobStatus.CANCELLING.name(),
                        recoveryTime,
                        batchSize
                );

        int recoveredCount = 0;

        for (AiJob job : expiredJobs) {

            // Recheck the state after acquiring the database lock.
            if (job.getStatus() != AiJobStatus.CANCELLING) {
                continue;
            }

            boolean recovered =
                    job.recoverExpiredCancellation(recoveryTime);

            if (!recovered) {
                continue;
            }

            markDocumentIndexManifestFailedIfPresent(
                    job,
                    "AI_JOB_CANCELLED",
                    "Document indexing was cancelled after its worker lease expired."
            );

            aiJobRepository.save(job);

            publishProgressEvent(
                    job,
                    AiJobProgressEventType.JOB_CANCELLED
            );

            recoveredCount++;
        }

        return recoveredCount;
    }


    /**
     * Calculates the retry delay for a recovered AI job.
     *
     * Attempt 1: 5 seconds
     * Attempt 2: 10 seconds
     * Attempt 3: 20 seconds
     * Attempt 4: 40 seconds
     * Later attempts: 60 seconds
     */
    private long calculateRecoveryRetryDelay(int attemptCount) {

        int exponent = Math.min(
                Math.max(attemptCount - 1, 0),
                4
        );

        return Math.min(
                5L * (1L << exponent),
                60L
        );
    }


    /**
     * Logs the recovery of an abandoned AI job.
     */
    private void logAiJobRecovery(
            AiJob job,
            Instant recoveryTime
    ) {

        // Keep recovery logging separate from normal inference logging.
        org.slf4j.LoggerFactory.getLogger(AiJobService.class)
                .warn(
                        "Recovering abandoned AI job {}. "
                                + "Attempts: {}/{}. Lease expiration: {}. Recovery time: {}.",
                        job.getId(),
                        job.getAttemptCount(),
                        job.getMaxAttempts(),
                        job.getLeaseExpiresAt(),
                        recoveryTime
                );
    }

    // ============================================================
    // TERMINAL RAG MANIFEST FAILURE
    // ============================================================

    /**
     * Marks a document-indexing manifest as permanently failed.
     *
     * This method must be called inside the transaction that
     * performs the corresponding terminal AI-job transition.
     *
     * Retryable attempts must never call this method.
     */
    /**
     * Marks a document-indexing manifest as permanently failed.
     *
     * A manifest is mandatory for normal terminal failure transitions.
     */
    private void markDocumentIndexManifestFailed(
            AiJob job,
            String errorCode,
            String errorMessage
    ) {

        updateDocumentIndexManifestFailed(
                job,
                errorCode,
                errorMessage,
                true
        );
    }


    /**
     * Marks a document-indexing manifest as failed when one exists.
     *
     * Used by cancellation paths to support legacy jobs that may
     * have been created before manifest creation was introduced.
     */
    private void markDocumentIndexManifestFailedIfPresent(
            AiJob job,
            String errorCode,
            String errorMessage
    ) {

        updateDocumentIndexManifestFailed(
                job,
                errorCode,
                errorMessage,
                false
        );
    }


    /**
     * Performs the manifest failure transition.
     *
     * @param requireManifest whether a missing manifest is an error
     */
    private void updateDocumentIndexManifestFailed(
            AiJob job,
            String errorCode,
            String errorMessage,
            boolean requireManifest
    ) {

        if (job.getJobType() != AiJobType.DOCUMENT_INDEXING
                && job.getJobType() != AiJobType.IMAGE_INDEXING) {
            return;
        }

        var manifestOptional =
                documentIndexVersionRepository
                        .findByAiJobIdForUpdate(job.getId());

        if (manifestOptional.isEmpty()) {

            if (requireManifest) {
                throw new IllegalStateException(
                        "Indexing manifest was not found for terminal AI job "
                                + job.getId()
                );
            }

            org.slf4j.LoggerFactory.getLogger(AiJobService.class)
                    .warn(
                            "indexing manifest was missing while "
                                    + "finalizing cancellation for AI job {}. "
                                    + "Skipping manifest update.",
                            job.getId()
                    );

            return;
        }

        DocumentIndexVersion manifest = manifestOptional.get();

        if (manifest.getStatus() == DocumentIndexStatus.FAILED) {
            return;
        }

        if (manifest.getStatus() != DocumentIndexStatus.INDEXING) {
            throw new IllegalStateException(
                    "Cannot fail a document-indexing manifest in state "
                            + manifest.getStatus()
            );
        }

        manifest.markFailed(errorCode, errorMessage);

        documentIndexVersionRepository.save(manifest);
    }

    /**
     * RAG indexing is available only when the API is configured
     * and Qdrant cleanup is enabled.
     *
     * Cleanup must remain available so object deletion cannot become
     * permanently blocked by indexing operations.
     */
    private boolean isRagIndexingAvailable() {
        return ragCleanupEnabled && ragClient.isConfigured();
    }

    /**
     * Rejects indexing requests when the required RAG lifecycle
     * operations are unavailable.
     */
    private void requireRagIndexingAvailable() {

        if (!ragCleanupEnabled) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "RAG indexing is unavailable because Qdrant cleanup is disabled."
            );
        }

        if (!ragClient.isConfigured()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "RAG indexing is not configured."
            );
        }
    }

}
