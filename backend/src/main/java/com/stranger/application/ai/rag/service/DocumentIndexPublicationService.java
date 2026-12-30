package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import com.stranger.application.ai.repository.AiJobRepository;

import com.stranger.application.ai.service.AiJobLeaseLostException;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.repository.StoredObjectRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;


/**
 * Publishes successfully indexed document versions.
 *
 * PostgreSQL is the authoritative source for determining
 * which document version is searchable.
 *
 * Publication and AI job completion happen inside one
 * database transaction.
 *
 * A worker cannot publish results after losing its lease.
 */
@Service
@RequiredArgsConstructor
public class DocumentIndexPublicationService {

    private final DocumentIndexVersionRepository indexVersionRepository;

    private final StoredObjectRepository objectRepository;

    private final AiJobRepository aiJobRepository;

    private final AiJobService aiJobService;


    /**
     * Publishes an indexed document version.
     *
     * The Python RAG service must have successfully uploaded
     * all document chunks to Qdrant before this method is called.
     *
     * @param indexVersionId manifest version identifier
     * @param leaseToken worker ownership token
     * @param chunkCount number of successfully indexed chunks
     *
     * @return newly published document version
     */
    @Transactional
    public DocumentIndexVersion publish(
            UUID indexVersionId,
            UUID leaseToken,
            int expectedAttemptNumber,
            int chunkCount
    ) {

        // --------------------------------------------------------
        // STEP 1: VALIDATE REQUEST
        // --------------------------------------------------------

        if (indexVersionId == null || leaseToken == null) {

            throw new IllegalArgumentException(
                    "Index version ID and worker lease token are required."
            );
        }

        if (expectedAttemptNumber < 1) {

            throw new IllegalArgumentException(
                    "Expected attempt number must be positive."
            );
        }

        if (chunkCount <= 0) {

            throw new IllegalArgumentException(
                    "A document must contain at least one indexed chunk."
            );
        }


        // --------------------------------------------------------
        // STEP 2: FIND THE INDEXING VERSION
        // --------------------------------------------------------

        /*
         * We first retrieve the manifest to obtain its immutable
         * object and AI job identifiers.
         *
         * We acquire its write lock later, after locking the
         * parent object and AI job.
         */
        DocumentIndexVersion initialVersion =
                indexVersionRepository.findById(indexVersionId)
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "Document indexing version not found."
                                )
                        );


        // --------------------------------------------------------
        // STEP 3: LOCK THE STOREAPP OBJECT
        // --------------------------------------------------------

        /*
         * This lock serializes competing publication attempts
         * belonging to the same object.
         *
         * It also ensures the object cannot transition into
         * deletion while publication is being processed.
         */
        StoredObject storedObject =
                objectRepository.findForIndexPublication(
                        initialVersion.getObjectId()
                ).orElseThrow(() ->
                        new IllegalStateException(
                                "StoreApp object no longer exists."
                        )
                );


        // --------------------------------------------------------
        // STEP 4: LOCK THE AI JOB
        // --------------------------------------------------------

        /*
         * The AI job row is locked before checking worker ownership.
         *
         * This prevents another transaction from recovering,
         * cancelling or replacing the worker lease concurrently.
         */
        AiJob aiJob = aiJobRepository
                .findByIdForUpdate(initialVersion.getAiJobId())
                .orElseThrow(() ->
                        new IllegalStateException(
                                "Associated AI job no longer exists."
                        )
                );


        // --------------------------------------------------------
        // STEP 5: LOCK THE INDEX MANIFEST
        // --------------------------------------------------------

        DocumentIndexVersion indexVersion =
                indexVersionRepository.findByIdForUpdate(indexVersionId)
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "Document indexing version no longer exists."
                                )
                        );


        // --------------------------------------------------------
        // STEP 6: VERIFY AI JOB IDENTITY
        // --------------------------------------------------------

        if (!aiJob.getId().equals(indexVersion.getAiJobId())) {

            throw new IllegalStateException(
                    "Indexing manifest and AI job identifiers do not match."
            );
        }

        if (!Objects.equals(
                aiJob.getOwnerId(),
                indexVersion.getOwnerId()
        )) {

            throw new IllegalStateException(
                    "AI job and indexing manifest owners do not match."
            );
        }

        if (!Objects.equals(
                aiJob.getInputObjectId(),
                indexVersion.getObjectId()
        )) {

            throw new IllegalStateException(
                    "AI job and indexing manifest objects do not match."
            );
        }

        boolean validIndexingTypeAndSource =
                (aiJob.getJobType() == AiJobType.DOCUMENT_INDEXING
                        && indexVersion.getSourceType() == DocumentSourceType.DOCUMENT)
                        || (aiJob.getJobType() == AiJobType.IMAGE_INDEXING
                        && indexVersion.getSourceType() == DocumentSourceType.IMAGE);

        if (!validIndexingTypeAndSource) {

            throw new IllegalStateException(
                    "AI job type does not match the indexing manifest source type."
            );
        }


        // --------------------------------------------------------
        // STEP 7: VERIFY WORKER LEASE
        // --------------------------------------------------------

        Instant now = Instant.now();

        if (!aiJob.isLeaseOwnedBy(leaseToken, now)) {

            throw new AiJobLeaseLostException(
                    "Worker no longer owns the document indexing job."
            );
        }

        if (aiJob.getStatus() != AiJobStatus.RUNNING) {

            throw new AiJobLeaseLostException(
                    "Document indexing job is no longer running."
            );
        }


        // --------------------------------------------------------

        // Verify that this worker owns the current indexing attempt.
        if (aiJob.getAttemptCount() != expectedAttemptNumber) {

            throw new AiJobLeaseLostException(
                    "Worker attempt no longer matches the current AI job attempt."
            );
        }
        // STEP 8: VERIFY STOREAPP OBJECT
        // --------------------------------------------------------

        if (!storedObject.getOwnerId().equals(
                indexVersion.getOwnerId()
        )) {

            throw new IllegalStateException(
                    "Document owner does not match the StoreApp object owner."
            );
        }

        if (storedObject.getStatus() != ObjectStatus.ACTIVE) {

            throw new IllegalStateException(
                    "Only ACTIVE StoreApp objects can be indexed."
            );
        }

        if (!Objects.equals(
                storedObject.getChecksumSha256(),
                indexVersion.getDocumentChecksum()
        )) {

            throw new IllegalStateException(
                    "Indexed document checksum does not match StoreApp metadata."
            );
        }


        // --------------------------------------------------------
        // STEP 9: VERIFY INDEX VERSION
        // --------------------------------------------------------

        if (indexVersion.getStatus() != DocumentIndexStatus.INDEXING) {

            throw new IllegalStateException(
                    "Only INDEXING versions can be published."
            );
        }

        // --------------------------------------------------------
        // STEP 10: LOCK PREVIOUS PUBLISHED VERSION
        // --------------------------------------------------------

        var previousVersion =
                indexVersionRepository.findPublishedVersionForUpdate(
                        indexVersion.getOwnerId(),
                        indexVersion.getObjectId(),
                        indexVersion.getSourceType(),
                        DocumentIndexStatus.PUBLISHED
                );


        // --------------------------------------------------------
        // STEP 11: SUPERSEDE PREVIOUS VERSION
        // --------------------------------------------------------

        if (previousVersion.isPresent()) {

            DocumentIndexVersion previous =
                    previousVersion.get();

            previous.supersede();

            indexVersionRepository.save(previous);

            /*
             * Explicitly flush this transition before publishing
             * the replacement.
             *
             * The PostgreSQL partial unique index permits only
             * one PUBLISHED version per object and source type.
             */
            indexVersionRepository.flush();
        }


        // --------------------------------------------------------
        // STEP 12: PUBLISH NEW VERSION
        // --------------------------------------------------------

        indexVersion.recordIndexedChunks(chunkCount);

        indexVersion.publish(now, expectedAttemptNumber);

        indexVersionRepository.save(indexVersion);

        indexVersionRepository.flush();


        // --------------------------------------------------------
        // STEP 13: COMPLETE THE AI JOB
        // --------------------------------------------------------

        /*
         * Reuse the existing lease-aware completion method.
         *
         * Because this service and AiJobService use REQUIRED
         * transaction propagation, the completion joins this
         * transaction rather than committing independently.
         *
         * If job completion fails, manifest publication also
         * rolls back.
         */
        String resultPayload =
                "{\"indexVersionId\":\""
                        + indexVersion.getId()
                        + "\",\"chunksIndexed\":"
                        + chunkCount
                        + "}";

        aiJobService.completeJob(
                aiJob.getId(),
                leaseToken,
                null,
                resultPayload
        );

        return indexVersion;
    }
}