package com.stranger.application.worker;

import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.service.ObjectService;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class ObjectDeletionRecoveryWorker {

    private static final Logger log =
            LoggerFactory.getLogger(ObjectDeletionRecoveryWorker.class);

    private final StoredObjectRepository objectRepository;

    // Reuse the existing deletion workflow.
    private final ObjectService objectService;

    // Maximum number of deletion candidates processed per cycle.
    @Value("${storeapp.deletion.recovery-batch-size:50}")
    private int batchSize;


    @Scheduled(
            fixedDelayString = "${storeapp.deletion.recovery-interval-ms:60000}"
    )
    public void recoverAbandonedDeletions() {

        // Validate the configured batch size.
        if (batchSize < 1) {
            log.error(
                    "Deletion recovery skipped. Batch size must be positive."
            );
            return;
        }

        // Find objects whose deletion operations were abandoned.
        List<UUID> objectIds =
                objectRepository.findExpiredDeletionCandidates(batchSize);

        if (objectIds.isEmpty()) {
            log.debug("No abandoned object deletions found.");
            return;
        }

        log.info(
                "Found {} objects requiring deletion recovery.",
                objectIds.size()
        );

        // Recover each object independently.
        for (UUID objectId : objectIds) {

            try {

                // ObjectService handles acquiring a new lease,
                // deleting physical data and removing database metadata.
                objectService.delete(objectId);

                log.info(
                        "Successfully recovered deletion of object {}.",
                        objectId
                );

            } catch (IOException | RuntimeException exception) {

                // One failed deletion must not stop recovery of other objects.
                // The object remains DELETING and can be retried later.
                log.error(
                        "Unable to recover deletion of object {}.",
                        objectId,
                        exception
                );
            }
        }
    }
}