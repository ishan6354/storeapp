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

import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.nio.file.Files;
import java.nio.file.Path;

import java.time.Instant;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;


/**
 * Background worker responsible for RAG document-indexing jobs.
 *
 * The worker reuses StoreApp's existing AI job infrastructure:
 *
 * - Atomic PostgreSQL job claiming.
 * - Lease heartbeat and ownership checks.
 * - Existing retry and failure transitions.
 * - Transactional document-version publication.
 *
 * Python performs document parsing, chunking, embedding and Qdrant
 * indexing. PostgreSQL remains authoritative for publication.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        prefix = "storeapp.ai.rag.worker",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class RagDocumentIndexingWorker {

    private static final int COPY_BUFFER_SIZE = 64 * 1024;

    private static final int DEFAULT_MAX_DOCUMENT_SIZE_BYTES =
            25 * 1024 * 1024;

    private final AiJobService aiJobService;

    private final ObjectService objectService;

    private final RagClient ragClient;

    private final DocumentIndexVersionRepository indexVersionRepository;

    private final DocumentIndexPublicationService publicationService;

    private final AiJobLeaseHeartbeatService heartbeatService;

    @Value("${storeapp.ai.rag.max-document-size-bytes:26214400}")
    private long maximumDocumentSizeBytes =
            DEFAULT_MAX_DOCUMENT_SIZE_BYTES;

    @Value("${storeapp.rag.cleanup.enabled:true}")
    private boolean ragCleanupEnabled = true;


    public RagDocumentIndexingWorker(
            AiJobService aiJobService,
            ObjectService objectService,
            RagClient ragClient,
            DocumentIndexVersionRepository indexVersionRepository,
            DocumentIndexPublicationService publicationService,
            AiJobLeaseHeartbeatService heartbeatService
    ) {

        this.aiJobService = aiJobService;
        this.objectService = objectService;
        this.ragClient = ragClient;
        this.indexVersionRepository = indexVersionRepository;
        this.publicationService = publicationService;
        this.heartbeatService = heartbeatService;
    }


    // ============================================================
    // 1. POLL THE AI JOB QUEUE
    // ============================================================

    /**
     * Processes at most one available document-indexing job.
     *
     * PostgreSQL performs the atomic claim through AiJobService.
     * Multiple StoreApp coordinators cannot claim the same job.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.rag.worker.poll-delay-ms:3000}",
            scheduler = "taskScheduler"
    )
    public void processNextJob() {

        if (!ragCleanupEnabled || !ragClient.isConfigured()) {
            return;
        }

        try {

            Optional<AiJob> nextJob =
                    aiJobService.claimNextQueuedJob(
                            AiJobType.DOCUMENT_INDEXING
                    );

            if (nextJob.isEmpty()) {
                return;
            }

            AiJob job = nextJob.get();

            UUID leaseToken = job.getLeaseToken();

            if (leaseToken == null) {

                log.error(
                        "Claimed RAG indexing job {} has no lease token.",
                        job.getId()
                );

                return;
            }

            log.info(
                    "Claimed RAG document-indexing job {}. Attempt: {}",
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
                    "RAG worker lost ownership of an indexing job.",
                    exception
            );

        } catch (Exception exception) {

            log.error(
                    "Unexpected error while polling the RAG indexing queue.",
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

        Path temporaryDocument = null;

        try {

            // ----------------------------------------------------
            // STEP 1: VERIFY JOB OWNERSHIP
            // ----------------------------------------------------

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            if (!updateProgress(
                    job,
                    lease,
                    5,
                    "Preparing document indexing."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 2: VALIDATE THE AI JOB
            // ----------------------------------------------------

            if (job.getJobType() != AiJobType.DOCUMENT_INDEXING) {

                throw new IllegalArgumentException(
                        "RAG worker received an unsupported AI job type."
                );
            }

            UUID inputObjectId = job.getInputObjectId();

            if (inputObjectId == null) {

                throw new IllegalArgumentException(
                        "Document-indexing job has no input object."
                );
            }

            if (job.getAttemptCount() < 1) {

                throw new IllegalArgumentException(
                        "Document-indexing attempt number is invalid."
                );
            }

            // ----------------------------------------------------
            // STEP 3: LOAD AND VALIDATE THE MANIFEST
            // ----------------------------------------------------

            DocumentIndexVersion manifest =
                    indexVersionRepository.findByAiJobId(jobId)
                            .orElseThrow(() ->
                                    new IllegalArgumentException(
                                            "Document indexing manifest was not found."
                                    )
                            );

            validateManifest(job, manifest);

            if (!updateProgress(
                    job,
                    lease,
                    15,
                    "Validated document indexing manifest."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 4: DOWNLOAD THE ORIGINAL STOREAPP OBJECT
            // ----------------------------------------------------

            ObjectDownload download = objectService.download(
                    inputObjectId,
                    job.getOwnerId()
            );

            if (download == null || download.metadata() == null) {

                throw new IllegalStateException(
                        "StoreApp returned incomplete document metadata."
                );
            }

            StoredObject metadata = download.metadata();

            validateStoredObject(
                    job,
                    manifest,
                    metadata
            );

            Resource resource = download.resource();

            if (resource == null) {

                throw new IllegalStateException(
                        "StoreApp returned no document resource."
                );
            }

            // ----------------------------------------------------
            // STEP 5: COPY DOCUMENT USING BOUNDED STREAMING
            // ----------------------------------------------------

            if (metadata.getSizeBytes() > maximumDocumentSizeBytes) {

                throw new IllegalArgumentException(
                        "Document exceeds the configured RAG indexing size limit."
                );
            }

            temporaryDocument = Files.createTempFile(
                    "storeapp-rag-index-",
                    ".upload"
            );

            long copiedBytes = copyDocument(
                    resource,
                    temporaryDocument,
                    metadata.getSizeBytes()
            );

            if (!updateProgress(
                    job,
                    lease,
                    40,
                    "Document downloaded and prepared for indexing."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 6: CHECK CANCELLATION AND LEASE OWNERSHIP
            // ----------------------------------------------------

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            // ----------------------------------------------------
            // STEP 7: SEND DOCUMENT TO PYTHON RAG
            // ----------------------------------------------------

            log.info(
                    "Sending document {} for RAG indexing. Job: {}, attempt: {}",
                    inputObjectId,
                    jobId,
                    job.getAttemptCount()
            );

            RagIndexingResponse indexingResponse =
                    ragClient.indexDocument(
                            temporaryDocument,
                            metadata.getOriginalFilename(),
                            job.getOwnerId(),
                            inputObjectId,
                            jobId,
                            manifest.getId(),
                            job.getAttemptCount(),
                            manifest.getDocumentChecksum(),
                            copiedBytes
                    );

            // ----------------------------------------------------
            // STEP 8: VERIFY RESPONSE AND LEASE OWNERSHIP
            // ----------------------------------------------------

            lease.assertOwned();

            if (stopIfNotRunning(job)) {
                return;
            }

            if (indexingResponse.chunksIndexed() <= 0) {

                throw new IllegalStateException(
                        "Python RAG returned no indexed chunks."
                );
            }

            if (!updateProgress(
                    job,
                    lease,
                    90,
                    "Document indexed. Publishing its version."
            )) {
                return;
            }

            // ----------------------------------------------------
            // STEP 9: PUBLISH TRANSACTIONALLY
            // ----------------------------------------------------

            /*
             * This service:
             *
             * - Locks the AI job and manifest.
             * - Revalidates lease ownership and attempt number.
             * - Publishes the document version.
             * - Completes the AI job in the same transaction.
             *
             * Do not call aiJobService.completeJob() separately.
             */
            lease.assertOwned();

            DocumentIndexVersion publishedVersion =
                    publicationService.publish(
                            manifest.getId(),
                            leaseToken,
                            job.getAttemptCount(),
                            indexingResponse.chunksIndexed()
                    );

            log.info(
                    "RAG document indexing completed. Job: {}, version: {}, chunks: {}",
                    jobId,
                    publishedVersion.getId(),
                    indexingResponse.chunksIndexed()
            );

        } catch (AiJobLeaseLostException exception) {

            /*
             * Never update job or manifest state after losing ownership.
             * Another coordinator may already own the next attempt.
             */
            log.warn(
                    "Stopping RAG indexing job {} because lease ownership was lost.",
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
                    "INVALID_RAG_INDEXING_REQUEST",
                    "The document does not satisfy RAG indexing requirements.",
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
                    "RAG_DOCUMENT_INDEXING_FAILED",
                    "The document could not be indexed.",
                    true,
                    exception
            );

        } finally {

            deleteTemporaryDocument(temporaryDocument, jobId);
        }
    }


    // ============================================================
    // 3. VALIDATE THE INDEXING MANIFEST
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

        if (manifest.getSourceType() != DocumentSourceType.DOCUMENT) {

            throw new IllegalArgumentException(
                    "Unsupported document source type."
            );
        }

        if (manifest.getStatus() != DocumentIndexStatus.INDEXING) {

            throw new IllegalArgumentException(
                    "Manifest is not available for indexing."
            );
        }

        String checksum = manifest.getDocumentChecksum();

        if (checksum == null
                || !checksum.matches("[0-9a-fA-F]{64}")) {

            throw new IllegalArgumentException(
                    "Manifest contains an invalid document checksum."
            );
        }
    }


    // ============================================================
    // 4. VALIDATE STORED OBJECT METADATA
    // ============================================================

    private void validateStoredObject(
            AiJob job,
            DocumentIndexVersion manifest,
            StoredObject metadata
    ) {

        if (!Objects.equals(
                metadata.getId(),
                job.getInputObjectId()
        )) {

            throw new IllegalArgumentException(
                    "Downloaded object identifier does not match the AI job."
            );
        }

        if (!Objects.equals(
                metadata.getOwnerId(),
                job.getOwnerId()
        )) {

            throw new IllegalArgumentException(
                    "Downloaded document belongs to another owner."
            );
        }

        if (metadata.getStatus() != ObjectStatus.ACTIVE) {

            throw new IllegalArgumentException(
                    "Only ACTIVE StoreApp objects can be indexed."
            );
        }

        if (metadata.getSizeBytes() <= 0) {

            throw new IllegalArgumentException(
                    "Document is empty."
            );
        }

        if (metadata.getChecksumSha256() == null
                || !metadata.getChecksumSha256().equalsIgnoreCase(
                        manifest.getDocumentChecksum()
                )) {

            throw new IllegalArgumentException(
                    "Stored object checksum does not match the manifest."
            );
        }

        if (metadata.getOriginalFilename() == null
                || metadata.getOriginalFilename().isBlank()) {

            throw new IllegalArgumentException(
                    "Original document filename is missing."
            );
        }
    }


    // ============================================================
    // 5. BOUNDED TEMPORARY FILE COPY
    // ============================================================

    private long copyDocument(
            Resource resource,
            Path destination,
            long expectedBytes
    ) throws IOException {

        if (maximumDocumentSizeBytes <= 0) {

            throw new IllegalStateException(
                    "Maximum RAG document size must be positive."
            );
        }

        if (expectedBytes <= 0
                || expectedBytes > maximumDocumentSizeBytes) {

            throw new IllegalArgumentException(
                    "Document size is outside the permitted range."
            );
        }

        long totalBytes = 0;

        byte[] buffer = new byte[COPY_BUFFER_SIZE];

        try (InputStream input = resource.getInputStream();
             OutputStream output = Files.newOutputStream(destination)) {

            int read;

            while ((read = input.read(buffer)) != -1) {

                if (read == 0) {
                    continue;
                }

                totalBytes += read;

                if (totalBytes > maximumDocumentSizeBytes) {

                    throw new IllegalArgumentException(
                            "Downloaded document exceeds the configured size limit."
                    );
                }

                if (totalBytes > expectedBytes) {

                    throw new IllegalArgumentException(
                            "Downloaded document exceeds its stored metadata size."
                    );
                }

                output.write(buffer, 0, read);
            }
        }

        if (totalBytes == 0) {

            throw new IllegalArgumentException(
                    "Downloaded document is empty."
            );
        }

        if (totalBytes != expectedBytes) {

            throw new IllegalArgumentException(
                    "Downloaded document size does not match StoreApp metadata."
            );
        }

        return totalBytes;
    }


    // ============================================================
    // 6. CHECK JOB CANCELLATION
    // ============================================================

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
                        "RAG indexing job {} acknowledged cancellation.",
                        originalJob.getId()
                );

            } catch (AiJobLeaseLostException exception) {

                log.warn(
                        "RAG indexing job {} could not acknowledge cancellation.",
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
                    "Could not inspect cancellation state for RAG job {}.",
                    job.getId(),
                    exception
            );

            return false;
        }
    }


    // ============================================================
    // 7. UPDATE JOB PROGRESS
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
    // 8. HANDLE PROCESSING FAILURE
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
                "RAG document indexing failed for job {}.",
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
                        "Scheduled RAG indexing retry for job {} at {}.",
                        jobId,
                        retryAt
                );

            } else {

                log.warn(
                        "RAG indexing job {} reached a terminal failure.",
                        jobId
                );
            }

            /*
             * AiJobService marks the manifest FAILED only when the
             * AI job reaches a terminal state. This transition and
             * cleanup scheduling happen in one PostgreSQL transaction.
             *
             * Retryable failures leave the manifest in INDEXING.
             * Python's terminal lifecycle fence serializes cleanup
             * with any indexing request still in progress.
             */

        } catch (AiJobLeaseLostException exceptionDuringHandling) {

            log.warn(
                    "Skipping RAG failure update for job {} because its lease was lost.",
                    jobId,
                    exceptionDuringHandling
            );

        } catch (Exception handlingException) {

            log.error(
                    "Failed to update RAG job failure state for {}.",
                    jobId,
                    handlingException
            );
        }
    }


    // ============================================================
    // 9. RETRY DELAY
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


    // ============================================================
    // 10. TEMPORARY FILE CLEANUP
    // ============================================================

    private void deleteTemporaryDocument(
            Path temporaryDocument,
            UUID jobId
    ) {

        if (temporaryDocument == null) {
            return;
        }

        try {

            Files.deleteIfExists(temporaryDocument);

        } catch (IOException exception) {

            log.warn(
                    "Could not delete temporary RAG document for job {}: {}",
                    jobId,
                    temporaryDocument,
                    exception
            );
        }
    }
}
