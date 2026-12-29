package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;

// Metadata stored in the Redis object-metadata cache.
import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.cache.ObjectMetadataCacheEntry;
import com.stranger.application.cache.ObjectMetadataCacheService;

// Object lifecycle and storage configuration.
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;

// Application-specific exceptions.
import com.stranger.application.exception.*;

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
import java.util.function.Supplier;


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

    /*
     * Coordinates document-index and Qdrant cleanup
     * before an object can be physically deleted.
     */
    private final RagObjectDeletionService ragObjectDeletionService;

    private final UploadSizeValidator uploadSizeValidator;



    // Activates uploaded objects and atomically queues internal VLM analysis.
    private final AiJobService aiJobService;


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
    public StoredObject upload(MultipartFile file, UUID ownerId) throws IOException {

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
        // The sanitized filename is validated against the database limit.
        String filename = sanitizeFilename(
                file.getOriginalFilename()
        );


        // Apply the general file-size limit first.
        uploadSizeValidator.validate(file.getSize());


        /*
         * Detect the actual file format using its signature.
         *
         * The client-provided filename and MIME type are not
         * authoritative.
         */
        String detectedContentType;

        try (InputStream signatureInput = file.getInputStream()) {

            detectedContentType =
                    FileSignatureDetector.detectContentType(
                            signatureInput,
                            file.getSize()
                    );
        }


        /*
         * Validate using the actual signature.
         *
         * When the format is unknown, the filename and declared
         * MIME type provide a conservative image-size fallback.
         */
        uploadSizeValidator.validateDetectedContent(
                file.getSize(),
                filename,
                file.getContentType(),
                detectedContentType
        );


        /*
         * Resolve the MIME type before creating database metadata.
         *
         * A detected file signature takes precedence over the
         * client-provided MIME type.
         */
        String resolvedContentType =
                FileSignatureDetector.resolveContentType(
                        detectedContentType,
                        file.getContentType()
                );


        /*
         * Validate the final MIME type that will actually be persisted.
         *
         * This avoids rejecting valid files merely because their
         * client-declared MIME type is unusually long.
         */
        UploadMetadataValidator.validateContentType(
                resolvedContentType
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
                        resolvedContentType,
                        file.getSize(),
                        ownerId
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


            /*
             * STEP 5: Activate the object and queue internal VLM analysis
             * when the uploaded file is an image.
             *
             * AiJobService performs both database operations atomically.
             * Non-image uploads are simply activated.
             */
            return aiJobService.activateLocalUploadAndQueueImageAnalysis(
                    ownerId,
                    savedObject.getId(),
                    checksum
            );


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
     * Downloads an object belonging to the authenticated user.
     *
     * The user must own the object.
     *
     * This is used by the normal authenticated download endpoint.
     */
    public ObjectDownload download(
            UUID objectId,
            UUID ownerId
    ) throws IOException {

        /*
         * Find an ACTIVE object belonging to the authenticated user.
         *
         * An object belonging to another user will not be returned.
         */
        StoredObject object = objectRepository
                .findByIdAndOwnerIdAndStatus(
                        objectId,
                        ownerId,
                        ObjectStatus.ACTIVE
                )
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

        // Both normal and shared downloads use the same download pipeline.
        return downloadStoredObject(object);
    }


    /**
     * Downloads an object through an authorized public sharing link.
     *
     * IMPORTANT:
     *
     * This method does not validate the sharing link itself.
     *
     * SharedLinkService performs that authorization before calling
     * this method.
     *
     * Here we only verify that the associated object still exists
     * and is ACTIVE.
     *
     * @param objectId ID of the object associated with the valid link
     * @return metadata and downloadable resource
     */
    public ObjectDownload downloadShared(
            UUID objectId
    ) throws IOException {

        /*
         * Find the object without checking its owner.
         *
         * Access is permitted because the caller has already
         * passed the sharing-link authorization check.
         *
         * The object must still be ACTIVE.
         */
        StoredObject object = objectRepository
                .findByIdAndStatus(
                        objectId,
                        ObjectStatus.ACTIVE
                )
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

        // Reuse the exact same physical download implementation.
        return downloadStoredObject(object);
    }


    /**
     * Performs the actual object download.
     *
     * Both authenticated downloads and public shared downloads
     * reach this method after authorization.
     *
     * LOCAL STORAGE:
     *
     * 1. Retrieve the expected checksum.
     * 2. Calculate the actual file checksum.
     * 3. Compare both checksums.
     * 4. Load the file as a Resource.
     *
     * DISTRIBUTED STORAGE:
     *
     * 1. Assess object availability.
     * 2. Reject unavailable or unreconstructable objects.
     * 3. Reconstruct the object through distributedDownloadService.
     *
     * @param object ACTIVE object metadata
     * @return object metadata and downloadable resource
     */
    private ObjectDownload downloadStoredObject(
            StoredObject object
    ) throws IOException {

        // Get the object's ID from its metadata.
        UUID objectId = object.getId();


        // ========================================================
        // DISTRIBUTED DOWNLOAD
        // ========================================================

        if (object.getStorageMode() == StorageMode.DISTRIBUTED) {

            /*
             * Check whether every required chunk has a usable
             * physical replica.
             */
            ObjectAvailabilityAssessment assessment =
                    chunkAvailabilityService.assessObject(objectId);


            /*
             * Reject downloads when the object cannot currently
             * be reconstructed.
             *
             * DEGRADED objects remain downloadable if every chunk
             * still has at least one usable copy.
             */
            if (assessment.status() == ObjectAvailabilityStatus.CONFIRMED_LOSS
                    || assessment.status() == ObjectAvailabilityStatus.TEMPORARILY_UNAVAILABLE
                    || assessment.status() == ObjectAvailabilityStatus.NO_VERIFIED_COPY) {

                throw new ObjectUnavailableException(
                        objectId,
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

        // Retrieve the checksum stored in PostgreSQL.
        String expectedChecksum = object.getChecksumSha256();


        // Calculate the checksum of the actual local file.
        String actualChecksum = storageService.calculateChecksum(objectId);


        /*
         * Compare both checksums.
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
        if (sanitized.isBlank()) {
            return "unnamed";
        }

        UploadMetadataValidator.validateFilename(sanitized);

        return sanitized;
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
    public Page<StoredObject> listActiveObjects(
            UUID ownerId,
            int page,
            int size
    ){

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
        // Return only ACTIVE objects owned by the authenticated user.
        return objectRepository.findAllByOwnerIdAndStatus(
                ownerId,
                ObjectStatus.ACTIVE,
                pageable
        );
    }


    // ============================================================
    // 5. DELETE OBJECT
    // ============================================================


    // ============================================================
// 5. DELETE OBJECT
// ============================================================

    // Normal deletion requested by an authenticated user.
// The user must own the object being deleted.
    public void delete(
            UUID objectId,
            UUID ownerId
    ) throws IOException {

        deleteWithLookup(
                objectId,
                () -> objectRepository
                        .findByIdAndOwnerId(objectId, ownerId)
                        .orElseThrow(() -> new ObjectNotFoundException(objectId))
        );
    }


    // Internal deletion used only by the recovery worker.
// It can retrieve objects belonging to any user.
    public void deleteForRecovery(UUID objectId) throws IOException {

        deleteWithLookup(
                objectId,
                () -> objectRepository
                        .findById(objectId)
                        .orElseThrow(() -> new ObjectNotFoundException(objectId))
        );
    }


    // Shared deletion implementation.
// Both normal deletion and recovery use this same method.
    private void deleteWithLookup(
            UUID objectId,
            Supplier<StoredObject> objectLookup
    ) throws IOException {

        // Measure the entire deletion operation.
        long deletionStartedAtNanos = System.nanoTime();

        try {

            // Retrieve the object using the lookup supplied by the caller.
            StoredObject object = objectLookup.get();

            /*
             * STEP 1: Attempt to acquire exclusive deletion ownership.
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
                 * STEP 2: Start the lease heartbeat.
                 *
                 * try-with-resources ensures scheduled renewal
                 * stops when deletion finishes.
                 */
                try (DeletionLeaseHeartbeatService.Lease heartbeat =
                             deletionHeartbeatService.start(objectId, leaseToken)) {

                    // STEP 3: Remove potentially stale cached metadata.
                    metadataCacheService.evict(objectId);

                    // STEP 4: Ensure RAG indexing and cleanup are finished.
                    boolean ragCleanupReady =
                            ragObjectDeletionService.prepareForObjectDeletion(
                                    object.getOwnerId(),
                                    objectId
                            );

                    if (!ragCleanupReady) {
                        throw new ObjectDeletionPendingException(
                                objectId,
                                "Document indexing or Qdrant cleanup is still pending"
                        );
                    }

                    // STEP 5: Remove physical data according to storage mode.
                    if (object.getStorageMode() == StorageMode.LOCAL) {

                        storageService.delete(objectId);

                    } else if (object.getStorageMode() == StorageMode.DISTRIBUTED) {

                        try {

                            // Attempt physical deletion on every configured storage node.
                            distributedObjectDeletionService
                                    .deleteObjectFromAllNodes(objectId);

                        } catch (IOException exception) {

                            /*
                             * Physical deletion is incomplete.
                             *
                             * Keep the object in DELETING state so that the recovery
                             * worker can retry once the unavailable node returns.
                             *
                             * The surrounding finally block still releases the lease.
                             */
                            throw new ObjectDeletionPendingException(
                                    objectId,
                                    exception
                            );
                        }
                    } else {

                        throw new IllegalStateException(
                                "Unsupported storage mode: " + object.getStorageMode()
                        );
                    }

                    /*
                     * STEP 5: Verify that this coordinator still owns
                     * the deletion lease.
                     */
                    heartbeat.assertOwned();

                    /*
                     * STEP 6: Remove PostgreSQL metadata.
                     * The coordinator verifies the lease token again.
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

                    // STEP 7: Remove any remaining cached metadata.
                    metadataCacheService.evict(objectId);
                }

            } finally {

                /*
                 * STEP 8: Release deletion ownership.
                 * This executes even when physical deletion fails.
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

            // Record elapsed time regardless of success or failure.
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
    public ObjectMetadataCacheEntry getCachedMetadata(
            UUID objectId,
            UUID ownerId
    ){

        // STEP 1: Check whether Redis has cached metadata.
        Optional<ObjectMetadataCacheEntry> cachedMetadata =
                metadataCacheService.get(objectId);

// STEP 2: Return cached metadata only when the owner matches.
        if (cachedMetadata.isPresent()
                && ownerId.equals(cachedMetadata.get().ownerId())) {

            return cachedMetadata.get();
        }

        /*
         * STEP 3: Cache miss or owner mismatch.
         *
         * PostgreSQL remains the source of truth.
         * Retrieve the object using both its ID and owner ID.
         */
        StoredObject object = objectRepository
                .findByIdAndOwnerIdAndStatus(
                        objectId,
                        ownerId,
                        ObjectStatus.ACTIVE
                )
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

// STEP 4: Build an owner-aware cache entry.
        ObjectMetadataCacheEntry cacheEntry =
                ObjectMetadataCacheEntry.from(object);

// STEP 5: Update Redis for subsequent requests.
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
    public ObjectAvailabilityAssessment getAvailability(
            UUID objectId,
            UUID ownerId
    ) {

        // Retrieve only objects that are currently ACTIVE.
        StoredObject object = objectRepository
                .findByIdAndOwnerIdAndStatus(
                        objectId,
                        ownerId,
                        ObjectStatus.ACTIVE
                )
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