package com.stranger.application.worker;

import com.stranger.application.service.AbandonedLocalUploadRecoveryService;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Finds direct LOCAL uploads abandoned beyond a configured timeout.
 *
 * Claimed objects are moved to DELETING. The existing
 * ObjectDeletionRecoveryWorker then performs physical cleanup
 * using the normal deletion lease and retry lifecycle.
 */
@Component
@RequiredArgsConstructor
public class AbandonedLocalUploadRecoveryWorker {

    private static final Logger log =
            LoggerFactory.getLogger(AbandonedLocalUploadRecoveryWorker.class);

    private final AbandonedLocalUploadRecoveryService recoveryService;

    @Value("${storeapp.local-upload-recovery.timeout-minutes:30}")
    private long timeoutMinutes;

    @Value("${storeapp.local-upload-recovery.batch-size:50}")
    private int batchSize;

    @Scheduled(
            fixedDelayString =
                    "${storeapp.local-upload-recovery.interval-ms:60000}"
    )
    public void recoverAbandonedLocalUploads() {

        if (timeoutMinutes <= 0 || batchSize <= 0) {

            log.error(
                    "Abandoned LOCAL upload recovery skipped: "
                            + "timeout and batch size must be positive."
            );

            return;
        }

        Instant cutoff = Instant.now().minus(
                Duration.ofMinutes(timeoutMinutes)
        );

        List<UUID> claimed =
                recoveryService.claimStaleLocalUploads(
                        cutoff,
                        batchSize
                );

        if (claimed.isEmpty()) {
            log.debug("No abandoned LOCAL uploads found.");
            return;
        }

        log.warn(
                "Claimed {} abandoned LOCAL uploads for deletion recovery: {}",
                claimed.size(),
                claimed
        );
    }
}