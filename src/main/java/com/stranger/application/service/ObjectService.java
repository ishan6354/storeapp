package com.stranger.application.service;

// Metadata stored in the Redis object-metadata cache.
import com.stranger.application.cache.ObjectMetadataCacheEntry;
import com.stranger.application.cache.ObjectMetadataCacheService;

// Object lifecycle and storage configuration.
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;

// Application-specific exceptions.
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.InvalidUploadException;
import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.exception.ObjectUnavailableException;

// Records application metrics.
import com.stranger.application.metrics.StoreAppMetrics;

// Database access.
import com.stranger.application.repository.StoredObjectRepository;

// Results returned by other application services.
import com.stranger.application.service.records.ObjectAvailabilityAssessment;
import com.stranger.application.service.records.ObjectDownload;

// Local filesystem operations.
import com.stranger.application.storage.LocalObjectStorageService;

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
import java.util.UUID;


/**
 * Provides the main application-level operations for stored objects.
 *
 * A stored object represents a file uploaded to StoreApp.
 *
 *
 * STORAGE MODES
 *
 * LOCAL:
 * The complete file is stored on the coordinator's local filesystem.
 *
 * DISTRIBUTED:
 * The file is divided into smaller chunks.
 * Those chunks are replicated across multiple storage nodes.
 *
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Upload local objects.
 * 2. Download local and distributed objects.
 * 3. Retrieve paginated object listings.
 * 4. Retrieve object metadata through Redis caching.
 * 5. Assess the availability of distributed objects.
 * 6. Coordinate local and distributed object deletion.
 *
 *
 * SERVICE COLLABORATION
 *
 * This class coordinates operations but delegates specialized
 * responsibilities to other services.
 *
 * LocalObjectStorageService:
 * Performs local filesystem operations.
 *
 * DistributedObjectDownloadService:
 * Retrieves and reconstructs distributed objects.
 *
 * DistributedObjectDeletionService:
 * Removes physical data from storage nodes.
 *
 * ChunkAvailabilityService:
 * Assesses whether distributed chunks can be reconstructed.
 *
 * ObjectMetadataCacheService:
 * Provides Redis caching for object metadata.
 *
 * ObjectDeletionCoordinatorService:
 * Manages database-backed deletion ownership.
 *
 * DeletionLeaseHeartbeatService:
 * Keeps deletion leases alive during long-running operations.
 *
 *
 * IMPORTANT UPLOAD DISTINCTION
 *
 * The upload() method in this class handles LOCAL uploads.
 *
 * Distributed multipart uploads use the separate upload workflow:
 *
 * UploadController
 * UploadCompletionService
 * DistributedChunkStorageService
 *
 *
 * DELETION SAFETY
 *
 * Distributed deletion uses a temporary database-backed lease.
 *
 * The heartbeat periodically renews that lease so another
 * coordinator cannot take ownership while physical deletion
 * is still running.
 */
@Service
@RequiredArgsConstructor
public class ObjectService {

    /*
     * Retrieves and updates the authoritative object metadata
     * stored in PostgreSQL.
     */
    private final StoredObjectRepository objectRepository;


    /*
     * Handles local filesystem operations such as storing,
     * loading, checksumming and deleting files.
     */
    private final LocalObjectStorageService storageService;


    /*
     * Handles downloading and reconstructing distributed objects
     * from their chunk replicas.
     */
    private final DistributedObjectDownloadService distributedDownloadService;


    /*
     * Reads, writes and invalidates cached object metadata in Redis.
     */
    private final ObjectMetadataCacheService metadataCacheService;


    /*
     * Determines the availability of individual chunks
     * and complete distributed objects.
     */
    private final ChunkAvailabilityService chunkAvailabilityService;


    /*
     * Deletes an object's physical chunks from storage nodes.
     */
    private final DistributedObjectDeletionService distributedObjectDeletionService;


    /*
     * Acquires, completes and releases database-backed
     * deletion leases.
     */
    private final ObjectDeletionCoordinatorService deletionCoordinatorService;


    /*
     * Periodically renews the deletion lease while deletion
     * is running.
     */
    private final DeletionLeaseHeartbeatService deletionHeartbeatService;


    /*
     * Records deletion successes, failures and execution duration.
     */
    private final StoreAppMetrics storeAppMetrics;


    // ============================================================
    // 1. UPLOAD LOCAL OBJECT
    // ============================================================

    /**
     * Uploads a file using the local object-storage implementation.
     *
     * PROCESS
     *
     * 1. Validate that the uploaded file is not empty.
     * 2. Sanitize its original filename.
     * 3. Create an object record in PostgreSQL.
     * 4. Stream the file into local storage.
     * 5. Calculate its SHA-256 checksum.
     * 6. Mark the object ACTIVE.
     * 7. Save the updated metadata.
     *
     *
     * FAILURE HANDLING
     *
     * If storage fails:
     *
     * - Attempt to remove partially written physical data.
     * - Mark the object FAILED.
     * - Attach cleanup failures to the original exception.
     *
     * The original failure is rethrown.
     *
     * @param file uploaded multipart file
     * @return saved object metadata
     * @throws IOException if the file cannot be stored or read
     * @throws InvalidUploadException if the uploaded file is empty
     */
    public StoredObject upload(MultipartFile file) throws IOException {

        /*
         * STEP 1: Validate the uploaded file.
         *
         * Empty uploads are not useful objects and should not
         * create database records.
         */
        if (file == null || file.isEmpty()) {

            throw new InvalidUploadException(
                    "Uploaded file is empty."
            );
        }


        // STEP 2: Remove any directory information from the filename.
        String filename = sanitizeFilename(
                file.getOriginalFilename()
        );


        /*
         * STEP 3: Create the initial PostgreSQL record.
         *
         * The object initially has its default non-active lifecycle state.
         * It becomes ACTIVE only after physical storage succeeds.
         */
        StoredObject savedObject = objectRepository.save(
                new StoredObject(
                        filename,
                        file.getContentType(),
                        file.getSize()
                )
        );


        try {

            /*
             * STEP 4: Stream the uploaded contents into local storage.
             *
             * InputStream allows the file to be read progressively
             * instead of loading the entire file into application memory.
             */
            String checksum;

            try (InputStream input = file.getInputStream()) {

                checksum = storageService.store(
                        savedObject.getId(),
                        input
                );
            }


            // STEP 5: Store the checksum and mark the object ACTIVE.
            savedObject.markActive(checksum);


            // STEP 6: Persist the final object metadata.
            return objectRepository.saveAndFlush(savedObject);


        } catch (IOException | RuntimeException exception) {

            /*
             * STORAGE FAILED.
             *
             * Attempt to remove any physical file that may have
             * been partially written.
             */
            try {

                storageService.delete(savedObject.getId());

            } catch (IOException cleanupException) {

                /*
                 * Preserve the original storage failure.
                 *
                 * The cleanup failure is attached as a suppressed
                 * exception rather than replacing the original cause.
                 */
                exception.addSuppressed(cleanupException);
            }


            /*
             * Mark the database record FAILED.
             *
             * This ensures the object does not remain incorrectly
             * represented as a usable object.
             */
            try {

                savedObject.markFailed();

                objectRepository.saveAndFlush(savedObject);

            } catch (RuntimeException statusException) {

                exception.addSuppressed(statusException);
            }


            // Propagate the original upload failure.
            throw exception;
        }
    }


    // ============================================================
    // 2. DOWNLOAD OBJECT
    // ============================================================

    /**
     * Downloads an ACTIVE object.
     *
     * The method supports both storage modes.
     *
     *
     * LOCAL DOWNLOAD
     *
     * 1. Retrieve the object's database metadata.
     * 2. Calculate the checksum of the local file.
     * 3. Compare it with the stored SHA-256 checksum.
     * 4. Return the file as a Resource.
     *
     *
     * DISTRIBUTED DOWNLOAD
     *
     * 1. Retrieve the object's availability assessment.
     * 2. Reject the download if no usable reconstruction is possible.
     * 3. Delegate chunk retrieval to DistributedObjectDownloadService.
     *
     *
     * Both paths return an ObjectDownload containing:
     *
     * - Object metadata.
     * - Downloadable Resource.
     *
     * @param objectId unique identifier of the object
     * @return object metadata and downloadable resource
     * @throws IOException if file access or download fails
     * @throws ObjectNotFoundException if the object is not ACTIVE
     * @throws ObjectUnavailableException if distributed data cannot
     *         currently be reconstructed
     * @throws ObjectIntegrityException if local checksum verification fails
     */
    public ObjectDownload download(UUID objectId) throws IOException {

        /*
         * Only ACTIVE objects can be downloaded.
         *
         * Objects that are uploading, failed or being deleted
         * are not treated as downloadable objects.
         */
        StoredObject object = objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));


        // ========================================================
        // DISTRIBUTED DOWNLOAD
        // ========================================================

        if (object.getStorageMode() == StorageMode.DISTRIBUTED) {

            /*
             * Check whether every required chunk has a usable
             * physical replica.
             *
             * This is an availability check, not an actual download.
             */
            ObjectAvailabilityAssessment assessment =
                    chunkAvailabilityService.assessObject(object.getId());


            /*
             * Reject downloads when the object cannot currently
             * be reconstructed.
             *
             * DEGRADED objects are still downloadable because
             * they have at least one usable copy of every chunk.
             */
            if (assessment.status() == ObjectAvailabilityStatus.CONFIRMED_LOSS
                    || assessment.status() == ObjectAvailabilityStatus.TEMPORARILY_UNAVAILABLE
                    || assessment.status() == ObjectAvailabilityStatus.NO_VERIFIED_COPY) {

                throw new ObjectUnavailableException(
                        object.getId(),
                        "Object cannot currently be reconstructed. Availability status: "
                                + assessment.status()
                );
            }


            // Retrieve and reconstruct the distributed object.
            Resource resource = distributedDownloadService.download(object);

            return new ObjectDownload(object, resource);
        }


        // ========================================================
        // LOCAL DOWNLOAD
        // ========================================================

        /*
         * Retrieve the checksum stored in PostgreSQL.
         *
         * This checksum represents the original uploaded file.
         */
        String expectedChecksum = object.getChecksumSha256();


        /*
         * Calculate the checksum of the actual local file.
         *
         * This detects modifications or corruption after upload.
         */
        String actualChecksum = storageService.calculateChecksum(objectId);


        /*
         * Compare the checksums.
         *
         * MessageDigest.isEqual() performs a comparison suitable
         * for cryptographic digest values.
         */
        if (expectedChecksum == null ||
                !MessageDigest.isEqual(
                        expectedChecksum.getBytes(StandardCharsets.US_ASCII),
                        actualChecksum.getBytes(StandardCharsets.US_ASCII)
                )) {

            throw new ObjectIntegrityException(objectId);
        }


        // Retrieve the local file as a Spring Resource.
        Resource objectPath = storageService.load(objectId);


        return new ObjectDownload(object, objectPath);
    }


    // ============================================================
    // 3. SANITIZE ORIGINAL FILENAME
    // ============================================================

    /**
     * Removes directory information from a client-provided filename.
     *
     * EXAMPLE
     *
     * Input:
     * C:\Users\Example\Documents\video.mp4
     *
     * Output:
     * video.mp4
     *
     *
     * WHY THIS IS NEEDED
     *
     * Clients may supply filenames containing directory separators.
     *
     * StoreApp only needs the original filename, not the directory
     * structure from the client's computer.
     *
     * If the filename is null, blank or contains no usable filename,
     * the method returns "unnamed".
     *
     * @param filename original filename supplied by the client
     * @return filename without directory information
     */
    private String sanitizeFilename(String filename) {

        if (filename == null || filename.isBlank()) {

            return "unnamed";
        }


        // Normalize Windows and Unix directory separators.
        String normalized = filename.replace('\\', '/');


        // Extract everything after the final directory separator.
        String sanitized = normalized.substring(
                normalized.lastIndexOf('/') + 1
        );


        // Handle filenames consisting entirely of directory separators.
        return sanitized.isBlank() ? "unnamed" : sanitized;
    }


    // ============================================================
    // 4. LIST ACTIVE OBJECTS
    // ============================================================

    /**
     * Retrieves ACTIVE objects using pagination.
     *
     * Results are ordered by creation time, newest first.
     *
     *
     * PAGINATION RULES
     *
     * - Page numbers start at zero.
     * - Page size must be between 1 and 100.
     *
     * EXAMPLE
     *
     * Page = 0
     * Size = 20
     *
     * Returns the newest 20 ACTIVE objects.
     *
     * @param page zero-based page number
     * @param size maximum number of objects per page
     * @return paginated ACTIVE object records
     * @throws InvalidRequestException if pagination parameters are invalid
     */
    public Page<StoredObject> listActiveObjects(int page, int size) {

        // Reject negative page numbers.
        if (page < 0) {

            throw new InvalidRequestException(
                    "Page number cannot be negative."
            );
        }


        // Prevent invalid or excessively large result pages.
        if (size < 1 || size > 100) {

            throw new InvalidRequestException(
                    "Page size must be between 1 and 100."
            );
        }


        /*
         * Create Spring Data's pagination request.
         *
         * Sorting by createdAt in descending order returns
         * the newest objects first.
         */
        Pageable pageable = PageRequest.of(
                page,
                size,
                Sort.by(Sort.Direction.DESC, "createdAt")
        );


        // Retrieve only ACTIVE objects belonging to the requested page.
        return objectRepository.findAllByStatus(
                ObjectStatus.ACTIVE,
                pageable
        );
    }


    // ============================================================
    // 5. DELETE OBJECT
    // ============================================================

    /**
     * Deletes an object and coordinates physical and database cleanup.
     *
     * The deletion workflow depends on the object's storage mode.
     *
     *
     * LOCAL:
     * Removes the complete file from local object storage.
     *
     * DISTRIBUTED:
     * Removes physical chunks from the configured storage nodes.
     *
     *
     * DELETION WORKFLOW
     *
     * 1. Retrieve the object.
     * 2. Acquire exclusive deletion ownership.
     * 3. Start the deletion heartbeat.
     * 4. Remove cached metadata.
     * 5. Delete physical data.
     * 6. Verify that the deletion lease is still owned.
     * 7. Remove PostgreSQL metadata.
     * 8. Evict cached metadata again.
     * 9. Release the deletion lease.
     * 10. Record metrics.
     *
     *
     * CONCURRENCY SAFETY
     *
     * The deletion lease prevents multiple coordinators from
     * independently completing deletion of the same object.
     *
     * The heartbeat renews ownership during long-running operations.
     *
     *
     * FAILURE HANDLING
     *
     * If physical deletion fails, the database object remains
     * available for the deletion-recovery worker.
     *
     * The lease is released in a finally block.
     *
     * @param objectId unique identifier of the object
     * @throws IOException if physical deletion fails
     * @throws ObjectNotFoundException if the object does not exist
     * @throws ObjectStateConflictException if deletion ownership
     *         cannot be acquired or deletion cannot be completed
     */
    public void delete(UUID objectId) throws IOException {

        // Measure the entire deletion operation.
        long deletionStartedAtNanos = System.nanoTime();


        try {

            // STEP 1: Retrieve the object's metadata and storage mode.
            StoredObject object = objectRepository
                    .findById(objectId)
                    .orElseThrow(() -> new ObjectNotFoundException(objectId));


            /*
             * STEP 2: Attempt to acquire exclusive deletion ownership.
             *
             * The coordinator returns a lease token only when
             * this operation successfully acquires the lease.
             */
            Optional<UUID> leaseTokenResult =
                    deletionCoordinatorService.beginDeletion(objectId);


            // Another coordinator or storage operation may be active.
            if (leaseTokenResult.isEmpty()) {

                throw new ObjectStateConflictException(
                        "Deletion is deferred because another deletion "
                                + "or storage operation is active. Please retry later."
                );
            }


            UUID leaseToken = leaseTokenResult.get();


            try {

                /*
                 * STEP 3: Start the lease heartbeat.
                 *
                 * try-with-resources ensures that scheduled renewal
                 * stops when the deletion operation finishes.
                 */
                try (DeletionLeaseHeartbeatService.Lease heartbeat =
                             deletionHeartbeatService.start(objectId, leaseToken)) {


                    // STEP 4: Remove potentially stale cached metadata.
                    metadataCacheService.evict(objectId);


                    // STEP 5: Remove physical data according to storage mode.
                    if (object.getStorageMode() == StorageMode.LOCAL) {

                        // Delete the complete local file.
                        storageService.delete(objectId);

                    } else if (object.getStorageMode() == StorageMode.DISTRIBUTED) {

                        /*
                         * Delete the object from every configured storage node.
                         *
                         * The distributed deletion service attempts cleanup
                         * independently on all configured nodes.
                         */
                        distributedObjectDeletionService
                                .deleteObjectFromAllNodes(objectId);

                    } else {

                        throw new IllegalStateException(
                                "Unsupported storage mode: " + object.getStorageMode()
                        );
                    }


                    /*
                     * STEP 6: Verify that this coordinator still owns
                     * the deletion lease.
                     *
                     * Do not permanently delete PostgreSQL metadata
                     * if lease renewal has failed.
                     */
                    heartbeat.assertOwned();


                    /*
                     * STEP 7: Remove the object's PostgreSQL metadata.
                     *
                     * The coordinator verifies the lease token again
                     * before deleting the database record.
                     */
                    boolean completed =
                            deletionCoordinatorService.completeDeletion(
                                    objectId,
                                    leaseToken
                            );


                    if (!completed) {

                        throw new ObjectStateConflictException(
                                "Deletion could not be completed because ownership was lost."
                        );
                    }


                    // STEP 8: Remove any cached metadata remaining for the object.
                    metadataCacheService.evict(objectId);
                }

            } finally {

                /*
                 * STEP 9: Release deletion ownership.
                 *
                 * This executes even when physical deletion fails.
                 *
                 * If completeDeletion() already removed the object,
                 * releaseDeletion() can simply return false.
                 */
                deletionCoordinatorService.releaseDeletion(
                        objectId,
                        leaseToken
                );
            }


            // Record success only after the deletion lifecycle completes.
            storeAppMetrics.recordDeletionSuccess();


        } catch (IOException | RuntimeException exception) {

            // Record an unsuccessful deletion attempt.
            storeAppMetrics.recordDeletionFailure();

            throw exception;

        } finally {

            /*
             * Record elapsed time regardless of success or failure.
             *
             * System.nanoTime() is suitable for measuring elapsed duration.
             */
            storeAppMetrics.recordDeletionDuration(
                    System.nanoTime() - deletionStartedAtNanos
            );
        }
    }


    // ============================================================
    // 6. GET OBJECT METADATA THROUGH CACHE
    // ============================================================

    /**
     * Retrieves ACTIVE object metadata using Redis as a cache.
     *
     * POSTGRESQL REMAINS THE SOURCE OF TRUTH.
     *
     * CACHE LOOKUP WORKFLOW
     *
     * 1. Look for the object metadata in Redis.
     * 2. Return the cached value if found.
     * 3. Otherwise, retrieve the metadata from PostgreSQL.
     * 4. Convert the database entity into ObjectMetadataCacheEntry.
     * 5. Populate Redis.
     * 6. Return the metadata.
     *
     * If Redis is unavailable, ObjectMetadataCacheService treats
     * the cache operation as a cache miss, allowing the PostgreSQL
     * lookup to continue.
     *
     * @param objectId unique identifier of the object
     * @return cached or newly retrieved object metadata
     * @throws ObjectNotFoundException if the object does not exist
     *         or is not ACTIVE
     */
    public ObjectMetadataCacheEntry getCachedMetadata(UUID objectId) {

        // STEP 1: Check Redis for existing metadata.
        Optional<ObjectMetadataCacheEntry> cachedMetadata =
                metadataCacheService.get(objectId);


        if (cachedMetadata.isPresent()) {

            // Cache hit: avoid another PostgreSQL query.
            return cachedMetadata.get();
        }


        /*
         * STEP 2: Cache miss.
         *
         * PostgreSQL is the authoritative source of metadata.
         *
         * Only ACTIVE objects are returned.
         */
        StoredObject object = objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));


        // STEP 3: Convert the entity into the cache representation.
        ObjectMetadataCacheEntry cacheEntry =
                ObjectMetadataCacheEntry.from(object);


        // STEP 4: Populate Redis for subsequent requests.
        metadataCacheService.put(cacheEntry);


        return cacheEntry;
    }


    // ============================================================
    // 7. GET OBJECT AVAILABILITY
    // ============================================================

    /**
     * Assesses whether a distributed object can currently be reconstructed.
     *
     * The object must exist and have ACTIVE status.
     *
     * This method does not download the object's contents.
     *
     * Instead, ChunkAvailabilityService examines its logical chunks
     * and determines whether usable replicas are available.
     *
     * Availability assessment is supported only for DISTRIBUTED objects.
     *
     * @param objectId unique identifier of the object
     * @return availability assessment for the complete object
     * @throws ObjectNotFoundException if the object does not exist
     *         or is not ACTIVE
     * @throws ObjectStateConflictException if the object uses LOCAL storage
     */
    public ObjectAvailabilityAssessment getAvailability(UUID objectId) {

        // Retrieve only objects that are currently ACTIVE.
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