package com.stranger.application.ai.service;

import org.springframework.stereotype.Service;
import org.springframework.core.io.Resource;

import java.time.Instant;
import java.util.UUID;

import com.stranger.application.ai.domain.AiImagePreview;
import com.stranger.application.ai.domain.AiImagePreviewStatus;
import com.stranger.application.ai.repository.AiImagePreviewRepository;
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.storage.AiImagePreviewStorageService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.time.Duration;

import java.util.HexFormat;
import java.util.List;

/**
 * Handles preview retrieval and explicit discard operations.
 *
 * PostgreSQL is authoritative for preview ownership and lifecycle.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiImagePreviewLifecycleService {

    private final AiImagePreviewRepository previewRepository;

    private final AiImagePreviewStorageService previewStorage;
    // Maximum number of preview rows processed in one cleanup cycle.
    @Value("${storeapp.ai.stable-diffusion.cleanup.batch-size:100}")
    private int cleanupBatchSize = 100;

    // Protect files that may still belong to an in-progress operation.
    @Value("${storeapp.ai.stable-diffusion.cleanup.orphan-grace:2h}")
    private Duration orphanGrace = Duration.ofHours(2);


    /**
     * Loads a preview belonging to the authenticated user.
     *
     * Only READY and unexpired previews can be retrieved.
     *
     * The PNG size and checksum are verified before it is returned.
     */
    @Transactional(readOnly = true)
    public Resource loadContent(
            UUID previewId,
            UUID ownerId
    ) throws IOException {

        if (previewId == null || ownerId == null) {
            throw new InvalidRequestException(
                    "Preview ID and owner ID are required."
            );
        }

        AiImagePreview preview = previewRepository
                .findByIdAndOwnerId(previewId, ownerId)
                .orElseThrow(() ->
                        new InvalidRequestException(
                                "Image preview was not found."
                        )
                );

        if (preview.getStatus() != AiImagePreviewStatus.READY) {
            throw new ObjectStateConflictException(
                    "This image preview is no longer available."
            );
        }

        if (preview.isExpiredAt(Instant.now())) {
            throw new ResponseStatusException(
                    HttpStatus.GONE,
                    "Image preview has expired."
            );
        }

        Resource resource = previewStorage.load(previewId);

        verifyPreviewFile(preview, resource);

        return resource;
    }


    /**
     * Discards a preview.
     *
     * The database transition commits before physical file deletion.
     * Cleanup is attempted after commit and can safely be retried.
     */
    @Transactional
    public void discard(
            UUID previewId,
            UUID ownerId
    ) {

        if (previewId == null || ownerId == null) {
            throw new InvalidRequestException(
                    "Preview ID and owner ID are required."
            );
        }

        AiImagePreview preview = previewRepository
                .findByIdAndOwnerIdForUpdate(previewId, ownerId)
                .orElseThrow(() ->
                        new InvalidRequestException(
                                "Image preview was not found."
                        )
                );

        AiImagePreviewStatus status = preview.getStatus();

        if (status == AiImagePreviewStatus.SAVED) {
            throw new ObjectStateConflictException(
                    "A saved preview cannot be discarded."
            );
        }

        if (status == AiImagePreviewStatus.READY) {

            Instant now = Instant.now();

            if (preview.isExpiredAt(now)) {
                preview.markExpired(now);
            } else {
                preview.markDiscarded(now);
            }

            previewRepository.save(preview);

        } else if (status != AiImagePreviewStatus.DISCARDED
                && status != AiImagePreviewStatus.EXPIRED) {

            throw new ObjectStateConflictException(
                    "Preview cannot be discarded in its current state."
            );
        }

        // Also retry physical cleanup for repeated discard requests.
        deleteAfterCommit(previewId);
    }


    /**
     * Expires previews and retries physical file cleanup.
     *
     * PostgreSQL row locks with SKIP LOCKED allow both coordinators
     * to execute this maintenance operation safely.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.stable-diffusion.cleanup.poll-delay-ms:60000}",
            scheduler = "taskScheduler"
    )
    @Transactional
    public void cleanupExpiredAndTerminalPreviews() {

        if (cleanupBatchSize <= 0
                || orphanGrace == null
                || orphanGrace.isZero()
                || orphanGrace.isNegative()) {

            log.error("Invalid Stable Diffusion preview cleanup configuration.");
            return;
        }

        Instant now = Instant.now();

        // Expire READY previews whose TTL has elapsed.
        List<AiImagePreview> expiredPreviews =
                previewRepository.findExpiredReadyPreviewsForUpdate(
                        now,
                        cleanupBatchSize
                );

        for (AiImagePreview preview : expiredPreviews) {

            if (preview.isExpiredAt(now)) {
                preview.markExpired(now);
            }
        }

        // Make expiration transitions visible to the next query.
        if (!expiredPreviews.isEmpty()) {
            previewRepository.saveAllAndFlush(expiredPreviews);
        }

        // Retry physical deletion for terminal previews.
        List<AiImagePreview> pendingCleanup =
                previewRepository.findTerminalPreviewsPendingFileCleanupForUpdate(
                        cleanupBatchSize
                );

        int deletedPreviewFiles = 0;

        for (AiImagePreview preview : pendingCleanup) {

            try {

                // Missing files are treated as already deleted.
                previewStorage.delete(preview.getId());

                preview.markFileDeleted(now);

                deletedPreviewFiles++;

            } catch (IOException exception) {

                // Keep file_deleted_at NULL so a later cycle retries.
                log.error(
                        "Could not clean up terminal preview file {}.",
                        preview.getId(),
                        exception
                );
            }
        }

        if (!pendingCleanup.isEmpty()) {
            previewRepository.saveAll(pendingCleanup);
        }

        Instant staleFileCutoff = now.minus(orphanGrace);

        // Remove abandoned worker staging files.
        try {

            int deletedStagingFiles =
                    previewStorage.deleteStaleStagingFiles(staleFileCutoff);

            if (deletedStagingFiles > 0) {
                log.info(
                        "Removed {} abandoned Stable Diffusion staging files.",
                        deletedStagingFiles
                );
            }

        } catch (IOException exception) {

            log.error(
                    "Could not scan abandoned Stable Diffusion staging files.",
                    exception
            );
        }

        // Remove old published PNG files only when PostgreSQL
        // confirms that no preview metadata references them.
        try {

            List<UUID> possibleOrphans =
                    previewStorage.findStalePublishedPreviewIds(staleFileCutoff);

            int deletedOrphanFiles = 0;

            for (UUID previewId : possibleOrphans) {

                if (previewRepository.existsById(previewId)) {
                    continue;
                }

                try {

                    previewStorage.delete(previewId);
                    deletedOrphanFiles++;

                } catch (IOException exception) {

                    log.error(
                            "Could not delete orphan preview file {}.",
                            previewId,
                            exception
                    );
                }
            }

            if (deletedOrphanFiles > 0) {
                log.info(
                        "Removed {} orphan Stable Diffusion preview files.",
                        deletedOrphanFiles
                );
            }

        } catch (IOException exception) {

            log.error(
                    "Could not scan orphan Stable Diffusion preview files.",
                    exception
            );
        }

        if (!expiredPreviews.isEmpty() || deletedPreviewFiles > 0) {
            log.info(
                    "Stable Diffusion preview cleanup completed. "
                            + "Expired: {}, terminal files deleted: {}.",
                    expiredPreviews.size(),
                    deletedPreviewFiles
            );
        }
    }

    /**
     * Verifies the physical preview against authoritative metadata.
     */
    private void verifyPreviewFile(
            AiImagePreview preview,
            Resource resource
    ) throws IOException {

        if (resource.contentLength() != preview.getSizeBytes()) {
            throw new IOException(
                    "Preview file size does not match its metadata."
            );
        }

        MessageDigest digest;

        try {
            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }

        long totalBytes = 0;

        try (
                InputStream input = new DigestInputStream(
                        resource.getInputStream(),
                        digest
                )
        ) {

            byte[] buffer = new byte[8192];

            int bytesRead;

            while ((bytesRead = input.read(buffer)) != -1) {

                if (bytesRead == 0) {
                    continue;
                }

                if (totalBytes > preview.getSizeBytes() - bytesRead) {
                    throw new IOException(
                            "Preview file exceeds its recorded size."
                    );
                }

                totalBytes += bytesRead;
            }
        }

        if (totalBytes != preview.getSizeBytes()) {
            throw new IOException(
                    "Preview file is incomplete."
            );
        }

        String actualChecksum = HexFormat.of().formatHex(
                digest.digest()
        );

        if (!actualChecksum.equals(preview.getChecksumSha256())) {
            throw new IOException(
                    "Preview checksum verification failed."
            );
        }
    }


    /**
     * Deletes a preview only after the lifecycle transaction commits.
     */
    private void deleteAfterCommit(UUID previewId) {

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException(
                    "Preview cleanup requires an active transaction."
            );
        }

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {

                    @Override
                    public void afterCommit() {

                        try {

                            previewStorage.delete(previewId);

                        } catch (IOException exception) {

                            /*
                             * The preview is already terminal in PostgreSQL.
                             * A later maintenance worker will retry deletion.
                             */
                            log.error(
                                    "Could not delete terminal preview file {}.",
                                    previewId,
                                    exception
                            );
                        }
                    }
                }
        );
    }
}