package com.stranger.application.service;

import com.stranger.application.repository.StoredObjectRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Claims stale LOCAL uploads for the existing deletion lifecycle.
 *
 * The SELECT FOR UPDATE SKIP LOCKED query and status transitions
 * execute in one PostgreSQL transaction.
 */
@Service
@RequiredArgsConstructor
public class AbandonedLocalUploadRecoveryService {

    private final StoredObjectRepository objectRepository;

    @Transactional
    public List<UUID> claimStaleLocalUploads(
            Instant cutoff,
            int batchSize
    ) {

        if (cutoff == null || batchSize <= 0) {
            throw new IllegalArgumentException(
                    "A cutoff and positive batch size are required."
            );
        }

        List<UUID> candidates =
                objectRepository.findStaleLocalUploadingObjectsForUpdate(
                        cutoff,
                        batchSize
                );

        if (candidates.isEmpty()) {
            return List.of();
        }

        List<UUID> claimed = new ArrayList<>();

        for (UUID objectId : candidates) {

            int updatedRows =
                    objectRepository.markStaleLocalUploadForDeletion(
                            objectId,
                            cutoff
                    );

            if (updatedRows == 1) {
                claimed.add(objectId);
            }
        }

        return List.copyOf(claimed);
    }
}