package com.stranger.application.ai.service;

import com.stranger.application.ai.domain.AiImagePreview;
import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.repository.AiImagePreviewRepository;
import com.stranger.application.ai.repository.AiJobRepository;
import com.stranger.application.exception.AiJobNotFoundException;
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.storage.AiImagePreviewStorageService;
import com.stranger.application.storage.AiImagePreviewStorageService.StagedPreview;
import com.stranger.application.websocket.dto.AiJobProgressEvent;
import com.stranger.application.websocket.dto.AiJobProgressEventType;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Completes Stable Diffusion generation jobs with temporary previews.
 *
 * The preview file and its PostgreSQL metadata are coordinated
 * through one transaction.
 *
 * A permanent StoredObject is deliberately not created here.
 */
@Service
@RequiredArgsConstructor
public class AiImagePreviewCompletionService {

    private static final Logger log =
            LoggerFactory.getLogger(AiImagePreviewCompletionService.class);

    private static final int GENERATED_IMAGE_WIDTH = 512;

    private static final int GENERATED_IMAGE_HEIGHT = 512;

    private final AiJobRepository aiJobRepository;

    private final AiImagePreviewRepository aiImagePreviewRepository;

    private final AiImagePreviewStorageService previewStorage;

    private final ApplicationEventPublisher eventPublisher;


    /**
     * Publishes a staged PNG, persists its metadata and completes
     * the corresponding IMAGE_GENERATION job.
     *
     * The job row is locked before the filesystem publication.
     * Therefore, a stale worker cannot publish after losing its lease.
     *
     * If the database transaction rolls back after publication,
     * the synchronization callback attempts to remove the PNG.
     */
    @Transactional(rollbackFor = IOException.class)
    public AiJob completeWithPreview(
            UUID jobId,
            UUID leaseToken,
            StagedPreview stagedPreview,
            int width,
            int height,
            Long generationSeed,
            long generationDurationMs,
            Instant expiresAt
    ) throws IOException {

        Objects.requireNonNull(jobId, "AI job ID is required.");
        Objects.requireNonNull(leaseToken, "Lease token is required.");
        Objects.requireNonNull(stagedPreview, "Staged preview is required.");
        Objects.requireNonNull(expiresAt, "Preview expiration is required.");

        // The staged file must belong to this worker attempt.
        if (!leaseToken.equals(stagedPreview.getLeaseToken())) {
            throw new AiJobLeaseLostException(
                    "Staged preview does not belong to the supplied lease."
            );
        }

        // Lock the job row until this transaction finishes.
        AiJob job = aiJobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() ->
                        new AiJobNotFoundException(jobId)
                );

        // Reject expired leases and workers that no longer own the job.
        if (!job.isLeaseOwnedBy(leaseToken, Instant.now())) {
            throw new AiJobLeaseLostException(
                    "Worker no longer owns the lease for AI job " + jobId
            );
        }

        if (job.getJobType() != AiJobType.IMAGE_GENERATION) {
            throw new InvalidRequestException(
                    "Only IMAGE_GENERATION jobs can complete with a preview."
            );
        }

        // This integration currently supports 512x512 PNG generation only.
        if (width != GENERATED_IMAGE_WIDTH
                || height != GENERATED_IMAGE_HEIGHT) {

            throw new InvalidRequestException(
                    "Generated preview dimensions must be 512x512."
            );
        }

        if (generationDurationMs < 0) {
            throw new InvalidRequestException(
                    "Generation duration cannot be negative."
            );
        }

        if (aiImagePreviewRepository.findByAiJobId(jobId).isPresent()) {
            throw new InvalidRequestException(
                    "An image preview already exists for this AI job."
            );
        }

        // Use the exact UUID already assigned to the staged file.
        AiImagePreview preview = new AiImagePreview(
                stagedPreview.getPreviewId(),
                job.getOwnerId(),
                jobId,
                stagedPreview.getSizeBytes(),
                stagedPreview.getChecksumSha256(),
                width,
                height,
                generationSeed,
                generationDurationMs,
                expiresAt
        );

        String resultPayload = buildResultPayload(preview);

        /*
         * Register cleanup before publication.
         *
         * The callback only deletes the destination if this transaction
         * actually published it. An existing destination is never deleted
         * merely because a move failed.
         */
        AtomicBoolean published = registerRollbackCleanup(
                preview.getId()
        );

        // Move the staged file without replacing an existing preview.
        previewStorage.publish(stagedPreview);

        published.set(true);

        // Persist preview metadata and complete the job together.
        aiImagePreviewRepository.save(preview);

        job.complete(
                null,
                resultPayload
        );

        AiJob completedJob = aiJobRepository.save(job);

        // Reuse StoreApp's existing AI job completion notification.
        eventPublisher.publishEvent(
                AiJobProgressEvent.from(
                        completedJob,
                        AiJobProgressEventType.JOB_COMPLETED
                )
        );

        return completedJob;
    }


    /**
     * Creates the public result payload stored on the completed AI job.
     */
    private String buildResultPayload(AiImagePreview preview) {

        String seedValue = preview.getGenerationSeed() == null
                ? "null"
                : preview.getGenerationSeed().toString();

        return "{"
                + "\"previewId\":\"" + preview.getId() + "\","
                + "\"contentType\":\"" + preview.getContentType() + "\","
                + "\"width\":" + preview.getWidth() + ","
                + "\"height\":" + preview.getHeight() + ","
                + "\"sizeBytes\":" + preview.getSizeBytes() + ","
                + "\"checksumSha256\":\"" + preview.getChecksumSha256() + "\","
                + "\"generationSeed\":" + seedValue + ","
                + "\"generationDurationMs\":" + preview.getGenerationDurationMs() + ","
                + "\"expiresAt\":\"" + preview.getExpiresAt() + "\","
                + "\"previewUrl\":\"/api/ai/previews/"
                + preview.getId() + "/content\""
                + "}";
    }


    /**
     * Registers filesystem cleanup if the surrounding transaction rolls back.
     */
    private AtomicBoolean registerRollbackCleanup(UUID previewId) {

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException(
                    "Preview completion requires an active transaction."
            );
        }

        AtomicBoolean published = new AtomicBoolean(false);

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {

                    @Override
                    public void afterCompletion(int status) {

                        if (status == STATUS_COMMITTED || !published.get()) {
                            return;
                        }

                        try {

                            previewStorage.delete(previewId);

                        } catch (IOException exception) {

                            log.error(
                                    "Could not remove preview {} after transaction rollback.",
                                    previewId,
                                    exception
                            );
                        }
                    }
                }
        );

        return published;
    }
}