package com.stranger.application.service;
import com.stranger.application.cache.ObjectMetadataCacheEntry;
import com.stranger.application.cache.ObjectMetadataCacheService;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.exception.*;
import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.service.records.ObjectDownload;
import com.stranger.application.storage.LocalObjectStorageService;
import io.prometheus.metrics.core.metrics.Counter;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import java.security.MessageDigest;
import java.util.Optional;
import java.util.Timer;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ObjectService {

    private final StoredObjectRepository objectRepository;
    private final LocalObjectStorageService storageService;
    private final DistributedObjectDownloadService distributedDownloadService;
    // Provides Redis caching for object metadata.
    private final ObjectMetadataCacheService metadataCacheService;

    private final ChunkAvailabilityService chunkAvailabilityService;

    private final DistributedObjectDeletionService distributedObjectDeletionService;

    private final ObjectDeletionCoordinatorService deletionCoordinatorService;

    private final DeletionLeaseHeartbeatService deletionHeartbeatService;

    // Records object deletion metrics for Prometheus.
    private final StoreAppMetrics storeAppMetrics;

    public StoredObject getMetadata(UUID objectId) {

        return objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));
    }


    public StoredObject upload(MultipartFile file) throws IOException {

        if (file == null || file.isEmpty()) {
            throw new InvalidUploadException("Uploaded file is empty.");
        }

        String filename = sanitizeFilename(file.getOriginalFilename());

        StoredObject savedObject = objectRepository.save(
                new StoredObject(
                        filename,
                        file.getContentType(),
                        file.getSize()
                )
        );

        try {
            // Save the file and calculate its SHA-256 checksum.
            String checksum;

            try (InputStream input = file.getInputStream()) {

                checksum = storageService.store(
                        savedObject.getId(),
                        input
                );
            }

            // 3. Save checksum and mark object as ACTIVE.
            savedObject.markActive(checksum);

            // 4. Update PostgreSQL.
            return objectRepository.saveAndFlush(savedObject);

        } catch (IOException | RuntimeException exception) {

            // Clean up partially written or completed file.
            try {
                storageService.delete(savedObject.getId());
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }

            // Mark the object as FAILED.
            try {
                savedObject.markFailed();
                objectRepository.saveAndFlush(savedObject);
            } catch (RuntimeException statusException) {
                exception.addSuppressed(statusException);
            }

            throw exception;
        }
    }

    public ObjectDownload download(UUID objectId) throws IOException {

        StoredObject object = objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));
        if (object.getStorageMode() == StorageMode.DISTRIBUTED) {

            // Check whether all chunks can currently be reconstructed.
            ObjectAvailabilityAssessment assessment =
                    chunkAvailabilityService.assessObject(object.getId());

            // Reject downloads when the object cannot currently be reconstructed.
            if (assessment.status() == ObjectAvailabilityStatus.CONFIRMED_LOSS
                    || assessment.status() == ObjectAvailabilityStatus.TEMPORARILY_UNAVAILABLE
                    || assessment.status() == ObjectAvailabilityStatus.NO_VERIFIED_COPY) {

                throw new ObjectUnavailableException(
                        object.getId(),
                        "Object cannot currently be reconstructed. Availability status: "
                                + assessment.status()
                );
            }

            // Download the distributed object.
            Resource resource = distributedDownloadService.download(object);

            return new ObjectDownload(object, resource);
        }


        String expectedChecksum = object.getChecksumSha256();

        String actualChecksum = storageService.calculateChecksum(objectId);

        if (expectedChecksum == null ||
                !MessageDigest.isEqual(
                        expectedChecksum.getBytes(StandardCharsets.US_ASCII),
                        actualChecksum.getBytes(StandardCharsets.US_ASCII)
                )) {

            throw new ObjectIntegrityException(objectId);
        }

        Resource objectPath = storageService.load(objectId);

        return new ObjectDownload(object, objectPath);
    }

    private String sanitizeFilename(String filename) {

        if (filename == null || filename.isBlank()) {
            return "unnamed";
        }

        // Remove any client-supplied directory path.
        String normalized = filename.replace('\\', '/');

        String sanitized = normalized.substring(
                normalized.lastIndexOf('/') + 1
        );

        return sanitized.isBlank() ? "unnamed" : sanitized;
    }

    public Page<StoredObject> listActiveObjects(int page, int size) {

        if (page < 0) {
            throw new InvalidRequestException(
                    "Page number cannot be negative."
            );
        }

        if (size < 1 || size > 100) {
            throw new InvalidRequestException(
                    "Page size must be between 1 and 100."
            );
        }

        Pageable pageable = PageRequest.of(
                page,
                size,
                Sort.by(Sort.Direction.DESC, "createdAt")
        );

        return objectRepository.findAllByStatus(
                ObjectStatus.ACTIVE,
                pageable
        );
    }

    public void delete(UUID objectId) throws IOException {

        // Measure the complete deletion operation.
        long deletionStartedAtNanos = System.nanoTime();

        try {

            // 1. Retrieve the object and determine its storage mode.
            StoredObject object = objectRepository
                    .findById(objectId)
                    .orElseThrow(() -> new ObjectNotFoundException(objectId));

            // 2. Acquire exclusive ownership of the deletion operation.
            Optional<UUID> leaseTokenResult =
                    deletionCoordinatorService.beginDeletion(objectId);

            // Another coordinator may already be deleting this object.
            if (leaseTokenResult.isEmpty()) {
                throw new ObjectStateConflictException(
                        "Deletion is deferred because another deletion or storage operation is active. Please retry later."
                );
            }

            UUID leaseToken = leaseTokenResult.get();

            try {

                // 3. Start the heartbeat to keep the deletion lease alive.
                try (DeletionLeaseHeartbeatService.Lease heartbeat =
                             deletionHeartbeatService.start(objectId, leaseToken)) {

                    // 4. Remove cached metadata immediately.
                    metadataCacheService.evict(objectId);

                    // 5. Delete physical data according to the storage mode.
                    if (object.getStorageMode() == StorageMode.LOCAL) {

                        storageService.delete(objectId);

                    } else if (object.getStorageMode() == StorageMode.DISTRIBUTED) {

                        distributedObjectDeletionService
                                .deleteObjectFromAllNodes(objectId);

                    } else {

                        throw new IllegalStateException(
                                "Unsupported storage mode: " + object.getStorageMode()
                        );
                    }

                    // 6. Verify that we still own the deletion lease.
                    heartbeat.assertOwned();

                    // 7. Remove PostgreSQL metadata.
                    boolean completed = deletionCoordinatorService.completeDeletion(
                            objectId,
                            leaseToken
                    );

                    if (!completed) {
                        throw new ObjectStateConflictException(
                                "Deletion could not be completed because ownership was lost."
                        );
                    }

                    // 8. Evict cached metadata after successful deletion.
                    metadataCacheService.evict(objectId);
                }

            } finally {

                // 9. Release the lease regardless of the outcome.
                deletionCoordinatorService.releaseDeletion(
                        objectId,
                        leaseToken
                );
            }

            // Record success only after the complete deletion lifecycle finishes.
            storeAppMetrics.recordDeletionSuccess();

        } catch (IOException | RuntimeException exception) {

            // Record unsuccessful deletion attempts.
            storeAppMetrics.recordDeletionFailure();

            throw exception;

        } finally {

            // Record duration for both successful and failed attempts.
            storeAppMetrics.recordDeletionDuration(
                    System.nanoTime() - deletionStartedAtNanos
            );
        }
    }
    public ObjectMetadataCacheEntry getCachedMetadata(UUID objectId) {

        // First check whether the object's metadata exists in Redis.
        var cachedMetadata = metadataCacheService.get(objectId);

        if (cachedMetadata.isPresent()) {

            // Cache hit: return metadata without querying PostgreSQL.
            return cachedMetadata.get();
        }

        // Cache miss: retrieve the authoritative object metadata from PostgreSQL.
        StoredObject object = objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

        // Convert the JPA entity into our cache-friendly record.
        ObjectMetadataCacheEntry cacheEntry =
                ObjectMetadataCacheEntry.from(object);

        // Populate Redis for subsequent requests.
        metadataCacheService.put(cacheEntry);

        return cacheEntry;
    }

    public ObjectAvailabilityAssessment getAvailability(UUID objectId) {

        // Only assess objects that are currently ACTIVE.
        StoredObject object = objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

        // Availability assessment currently applies to distributed objects.
        if (object.getStorageMode() != StorageMode.DISTRIBUTED) {
            throw new ObjectStateConflictException(
                    "Availability assessment is only supported for distributed objects."
            );
        }

        // Assess all chunks belonging to this object.
        return chunkAvailabilityService.assessObject(objectId);
    }
}