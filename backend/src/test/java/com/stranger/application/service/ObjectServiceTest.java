package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.cache.ObjectMetadataCacheService;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.ObjectDeletionPendingException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.InvalidUploadException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.exception.ObjectUnavailableException;
import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.service.records.ObjectAvailabilityAssessment;
import com.stranger.application.service.records.ObjectDownload;
import com.stranger.application.storage.LocalObjectStorageService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;


/**
 * Tests the complete object-deletion orchestration performed by ObjectService.
 *
 * These tests verify:
 *
 * 1. Local and distributed physical deletion.
 * 2. Object ownership and recovery lookups.
 * 3. Deletion lease acquisition.
 * 4. Heartbeat ownership verification.
 * 5. Database metadata deletion.
 * 6. Lease release and heartbeat cleanup.
 * 7. Cache eviction.
 * 8. Success, failure, and duration metrics.
 *
 * External services are mocked because these are unit tests.
 */
@ExtendWith(MockitoExtension.class)
class ObjectServiceTest {

    // ============================================================
    // MOCKED DEPENDENCIES
    // ============================================================

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private LocalObjectStorageService storageService;

    @Mock
    private DistributedObjectDownloadService distributedDownloadService;

    @Mock
    private ObjectMetadataCacheService metadataCacheService;

    @Mock
    private ChunkAvailabilityService chunkAvailabilityService;

    @Mock
    private DistributedObjectDeletionService distributedObjectDeletionService;

    @Mock
    private ObjectDeletionCoordinatorService deletionCoordinatorService;

    @Mock
    private DeletionLeaseHeartbeatService deletionHeartbeatService;

    @Mock
    private DeletionLeaseHeartbeatService.Lease heartbeatLease;

    @Mock
    private StoreAppMetrics storeAppMetrics;

    @Mock
    private RagObjectDeletionService ragObjectDeletionService;

    @Mock
    private AiJobService aiJobService;



    // ============================================================
    // TEST OBJECTS
    // ============================================================

    private ObjectService objectService;

    private StoredObject storedObject;

    private UUID objectId;

    private UUID ownerId;

    private UUID leaseToken;


    // ============================================================
    // SETUP
    // ============================================================

    @BeforeEach
    void setUp() {

        // Construct ObjectService with all its mocked dependencies.
        objectService = new ObjectService(
                objectRepository,
                storageService,
                distributedDownloadService,
                metadataCacheService,
                chunkAvailabilityService,
                distributedObjectDeletionService,
                deletionCoordinatorService,
                deletionHeartbeatService,
                storeAppMetrics,
                ragObjectDeletionService,
                new UploadSizeValidator(1073741824L),
                aiJobService,
                mock(
                        LocalObjectUploadCompletionService.class,
                        invocation -> {
                            UUID uploadOwnerId = invocation.getArgument(0);
                            UUID uploadObjectId = invocation.getArgument(1);
                            java.io.InputStream input = invocation.getArgument(2);

                            String checksum = storageService.store(
                                    uploadObjectId,
                                    input
                            );

                            return aiJobService.activateLocalUploadAndQueueImageAnalysis(
                                    uploadOwnerId,
                                    uploadObjectId,
                                    checksum
                            );
                        }
                )
        );


        // Create identifiers for this test.
        ownerId = UUID.randomUUID();

        leaseToken = UUID.randomUUID();

        // Create a real ACTIVE object using the normal domain constructor.
        storedObject = createLocalActiveObject();

        objectId = storedObject.getId();
    }


    // ============================================================
    // HELPER METHODS
    // ============================================================

    /**
     * Creates a valid ACTIVE object stored locally.
     *
     * markActive() requires a valid 64-character checksum.
     */
    private StoredObject createLocalActiveObject() {

        StoredObject object = new StoredObject(
                "test-video.mp4",
                "video/mp4",
                1024,
                ownerId
        );

        object.markActive("a".repeat(64));

        return object;
    }


    /**
     * Creates a valid ACTIVE object stored across storage nodes.
     */
    private StoredObject createDistributedActiveObject() {

        StoredObject object = new StoredObject(
                "distributed-video.mp4",
                "video/mp4",
                2048,
                ownerId
        );

        object.markDistributedActive("b".repeat(64));

        return object;
    }


    /**
     * Configures the mocks required to begin a deletion successfully.
     *
     * The coordinator grants a lease, and the heartbeat service
     * returns a handle that ObjectService can use to verify ownership.
     */
    private void stubSuccessfulDeletionStart() {

        when(deletionCoordinatorService.beginDeletion(objectId))
                .thenReturn(Optional.of(leaseToken));

        when(deletionHeartbeatService.start(objectId, leaseToken))
                .thenReturn(heartbeatLease);

        when(ragObjectDeletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        )).thenReturn(true);

    }


    // ============================================================
    // 1. SUCCESSFUL LOCAL DELETION
    // ============================================================

    @Test
    void shouldRejectDirectUploadWithContentTypeLongerThan255Characters() throws IOException {

        MultipartFile file = mock(MultipartFile.class);

        when(file.isEmpty()).thenReturn(false);
        when(file.getOriginalFilename()).thenReturn("document.pdf");
        when(file.getContentType()).thenReturn("x".repeat(256));

        when(file.getSize()).thenReturn(4L);

        when(file.getInputStream()).thenReturn(
                new ByteArrayInputStream(
                        new byte[]{1, 2, 3, 4}
                )
        );

        assertThrows(
                InvalidUploadException.class,
                () -> objectService.upload(file, ownerId)
        );

        verifyNoInteractions(objectRepository, storageService);
    }
    @Test
    void shouldRejectLocalUploadAboveMaximumBeforePersistingOrStoring() {

        MultipartFile file = mock(MultipartFile.class);

        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn(1_073_741_825L);

        assertThrows(
                InvalidUploadException.class,
                () -> objectService.upload(file, ownerId)
        );

        verifyNoInteractions(
                objectRepository,
                storageService
        );
    }

    @Test
    void shouldRejectFilenameAboveDatabaseLimitBeforePersistingOrStoring() {

        MultipartFile file = mock(MultipartFile.class);

        when(file.isEmpty()).thenReturn(false);
        when(file.getOriginalFilename()).thenReturn("x".repeat(256));

        InvalidUploadException exception = assertThrows(
                InvalidUploadException.class,
                () -> objectService.upload(file, ownerId)
        );

        assertEquals(
                "Filename cannot exceed 255 characters.",
                exception.getMessage()
        );

        verifyNoInteractions(
                objectRepository,
                storageService
        );
    }

    @Test
    void shouldSuccessfullyDeleteLocalObject() throws IOException {

        // Arrange
        stubSuccessfulDeletionStart();

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        when(deletionCoordinatorService.completeDeletion(
                objectId,
                leaseToken
        )).thenReturn(true);


        // Act
        objectService.delete(objectId, ownerId);


        // Assert: the correct physical storage operation was performed.
        verify(storageService).delete(objectId);

        // Distributed deletion must not be invoked.
        verifyNoInteractions(distributedObjectDeletionService);

        // Verify that ownership was checked before metadata deletion.
        verify(heartbeatLease).assertOwned();

        // Metadata must be deleted only after physical deletion.
        verify(deletionCoordinatorService)
                .completeDeletion(objectId, leaseToken);

        // The cache is evicted before and after deletion.
        verify(metadataCacheService, times(2)).evict(objectId);

        // Heartbeat and deletion lease must both be cleaned up.
        verify(heartbeatLease).close();

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        // Successful deletion metrics.
        verify(storeAppMetrics).recordDeletionSuccess();

        verify(storeAppMetrics, never()).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());
    }


    // ============================================================
    // 2. SUCCESSFUL DISTRIBUTED DELETION
    // ============================================================

    @Test
    void shouldSuccessfullyDeleteDistributedObject() throws IOException {

        // Arrange
        storedObject = createDistributedActiveObject();

        objectId = storedObject.getId();

        stubSuccessfulDeletionStart();

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        when(deletionCoordinatorService.completeDeletion(
                objectId,
                leaseToken
        )).thenReturn(true);


        // Act
        objectService.delete(objectId, ownerId);


        // Assert: distributed storage deletion must be invoked.
        verify(distributedObjectDeletionService)
                .deleteObjectFromAllNodes(objectId);

        // Local storage deletion must not be invoked.
        verifyNoInteractions(storageService);

        verify(heartbeatLease).assertOwned();

        verify(deletionCoordinatorService)
                .completeDeletion(objectId, leaseToken);

        verify(metadataCacheService, times(2)).evict(objectId);

        verify(heartbeatLease).close();

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        verify(storeAppMetrics).recordDeletionSuccess();

        verify(storeAppMetrics, never()).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());
    }


    // ============================================================
    // 3. OBJECT DOES NOT EXIST OR DOES NOT BELONG TO OWNER
    // ============================================================

    @Test
    void shouldRejectDeletionWhenObjectDoesNotExist() {

        // Arrange
        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.empty());


        // Act and Assert
        assertThrows(
                ObjectNotFoundException.class,
                () -> objectService.delete(objectId, ownerId)
        );


        // A deletion lease must never be acquired.
        verify(deletionCoordinatorService, never())
                .beginDeletion(any(UUID.class));

        // Physical storage must remain untouched.
        verifyNoInteractions(storageService);

        verifyNoInteractions(distributedObjectDeletionService);

        // No heartbeat should be started.
        verifyNoInteractions(deletionHeartbeatService);

        // Failure must be recorded.
        verify(storeAppMetrics).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());

        verify(storeAppMetrics, never()).recordDeletionSuccess();
    }


    // ============================================================
    // 4. DELETION LEASE IS UNAVAILABLE
    // ============================================================

    @Test
    void shouldRejectDeletionWhenLeaseCannotBeAcquired() {

        // Arrange
        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        // Another coordinator or active storage operation prevents deletion.
        when(deletionCoordinatorService.beginDeletion(objectId))
                .thenReturn(Optional.empty());


        // Act and Assert
        assertThrows(
                ObjectStateConflictException.class,
                () -> objectService.delete(objectId, ownerId)
        );


        // Physical deletion must not begin.
        verifyNoInteractions(storageService);

        verifyNoInteractions(distributedObjectDeletionService);

        // No heartbeat should be started without a lease.
        verifyNoInteractions(deletionHeartbeatService);

        // The cache must not be evicted because physical deletion never began.
        verifyNoInteractions(metadataCacheService);

        // Failure metrics must be recorded.
        verify(storeAppMetrics).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());

        verify(storeAppMetrics, never()).recordDeletionSuccess();
    }


    // ============================================================
    // 5. LOCAL PHYSICAL DELETION FAILS
    // ============================================================

    @Test
    void shouldNotCompleteDeletionWhenLocalStorageDeletionFails() throws IOException {

        // Arrange
        stubSuccessfulDeletionStart();

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        IOException storageException =
                new IOException("Local storage deletion failed.");

        doThrow(storageException)
                .when(storageService)
                .delete(objectId);


        // Act
        IOException thrownException = assertThrows(
                IOException.class,
                () -> objectService.delete(objectId, ownerId)
        );


        // Assert: preserve the original storage exception.
        assertSame(storageException, thrownException);

        // Database metadata must not be deleted.
        verify(deletionCoordinatorService, never())
                .completeDeletion(objectId, leaseToken);

        // The cache was evicted before physical deletion.
        verify(metadataCacheService, times(1)).evict(objectId);

        // Heartbeat and lease cleanup must still happen.
        verify(heartbeatLease).close();

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        // Failure metrics must be recorded.
        verify(storeAppMetrics).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());

        verify(storeAppMetrics, never()).recordDeletionSuccess();
    }


    // ============================================================
    // 6. DISTRIBUTED PHYSICAL DELETION FAILS
    // ============================================================


    @Test
    void shouldNotCompleteDeletionWhenDistributedStorageDeletionFails()
            throws IOException {

        // Arrange
        storedObject = createDistributedActiveObject();

        objectId = storedObject.getId();

        stubSuccessfulDeletionStart();

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        IOException storageException =
                new IOException("Distributed storage deletion failed.");

        doThrow(storageException)
                .when(distributedObjectDeletionService)
                .deleteObjectFromAllNodes(objectId);

        // Act
        ObjectDeletionPendingException thrownException = assertThrows(
                ObjectDeletionPendingException.class,
                () -> objectService.delete(objectId, ownerId)
        );

        // Assert: the original storage exception must be preserved.
        assertSame(storageException, thrownException.getCause());

        // Metadata must remain because physical deletion failed.
        verify(deletionCoordinatorService, never())
                .completeDeletion(objectId, leaseToken);

        // Cache eviction happened before the failed physical operation.
        verify(metadataCacheService, times(1)).evict(objectId);

        // Cleanup must still happen.
        verify(heartbeatLease).close();

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        verify(storeAppMetrics).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());

        verify(storeAppMetrics, never()).recordDeletionSuccess();
    }

    // ============================================================
    // 7. HEARTBEAT REPORTS LOST OWNERSHIP
    // ============================================================

    @Test
    void shouldNotCompleteDeletionWhenHeartbeatOwnershipIsLost()
            throws IOException {

        // Arrange
        stubSuccessfulDeletionStart();

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        IllegalStateException ownershipException =
                new IllegalStateException(
                        "Deletion operation no longer owns its lease."
                );

        doThrow(ownershipException)
                .when(heartbeatLease)
                .assertOwned();


        // Act and Assert
        IllegalStateException thrownException = assertThrows(
                IllegalStateException.class,
                () -> objectService.delete(objectId, ownerId)
        );

        assertSame(ownershipException, thrownException);

        /*
         * Physical deletion has already happened at this point.
         *
         * However, ObjectService must not delete database metadata
         * after the heartbeat reports that lease ownership was lost.
         */
        verify(storageService).delete(objectId);

        verify(deletionCoordinatorService, never())
                .completeDeletion(objectId, leaseToken);

        // Cleanup still happens.
        verify(heartbeatLease).close();

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        verify(storeAppMetrics).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());

        verify(storeAppMetrics, never()).recordDeletionSuccess();
    }


    // ============================================================
    // 8. COORDINATOR REFUSES TO COMPLETE DELETION
    // ============================================================

    @Test
    void shouldFailWhenCoordinatorCannotCompleteDeletion()
            throws IOException {

        // Arrange
        stubSuccessfulDeletionStart();

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        when(deletionCoordinatorService.completeDeletion(
                objectId,
                leaseToken
        )).thenReturn(false);


        // Act and Assert
        assertThrows(
                ObjectStateConflictException.class,
                () -> objectService.delete(objectId, ownerId)
        );


        // Physical deletion was attempted successfully.
        verify(storageService).delete(objectId);

        // The coordinator refused metadata deletion.
        verify(deletionCoordinatorService)
                .completeDeletion(objectId, leaseToken);

        // The second cache eviction must not happen.
        verify(metadataCacheService, times(1)).evict(objectId);

        // Cleanup must still happen.
        verify(heartbeatLease).close();

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        verify(storeAppMetrics).recordDeletionFailure();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());

        verify(storeAppMetrics, never()).recordDeletionSuccess();
    }


    // ============================================================
    // 9. RECOVERY DELETION USES UNRESTRICTED OBJECT LOOKUP
    // ============================================================

    @Test
    void shouldUseObjectIdLookupForRecoveryDeletion() throws IOException {

        // Arrange
        stubSuccessfulDeletionStart();

        when(objectRepository.findById(objectId))
                .thenReturn(Optional.of(storedObject));

        when(deletionCoordinatorService.completeDeletion(
                objectId,
                leaseToken
        )).thenReturn(true);


        // Act
        objectService.deleteForRecovery(objectId);


        // Assert: recovery lookup must not require an owner ID.
        verify(objectRepository).findById(objectId);

        verify(objectRepository, never())
                .findByIdAndOwnerId(any(UUID.class), any(UUID.class));

        // The rest of the deletion process must still be performed.
        verify(storageService).delete(objectId);

        verify(heartbeatLease).assertOwned();

        verify(deletionCoordinatorService)
                .completeDeletion(objectId, leaseToken);

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        verify(storeAppMetrics).recordDeletionSuccess();

        verify(storeAppMetrics).recordDeletionDuration(anyLong());
    }


    // ============================================================
    // 10. VERIFY DELETION OPERATION ORDER
    // ============================================================

    @Test
    void shouldPerformDeletionOperationsInCorrectOrder() throws IOException {

        // Arrange
        stubSuccessfulDeletionStart();

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        when(deletionCoordinatorService.completeDeletion(
                objectId,
                leaseToken
        )).thenReturn(true);


        // Act
        objectService.delete(objectId, ownerId);


        // Assert: verify the important operations in sequence.
        InOrder order = inOrder(
                metadataCacheService,
                ragObjectDeletionService,
                storageService,

                heartbeatLease,
                deletionCoordinatorService,
                storeAppMetrics
        );

        // 1. Evict potentially stale cached metadata.
        order.verify(metadataCacheService).evict(objectId);

        // 2. Delete the physical local object.
        order.verify(storageService).delete(objectId);

        // 3. Verify that the heartbeat still owns the lease.
        order.verify(heartbeatLease).assertOwned();

        // 4. Permanently delete database metadata.
        order.verify(deletionCoordinatorService)
                .completeDeletion(objectId, leaseToken);

        // 5. Evict metadata again after successful completion.
        order.verify(metadataCacheService).evict(objectId);

        // 6. Record successful deletion.
        order.verify(storeAppMetrics).recordDeletionSuccess();

        // Duration is recorded at the end of the operation.
        order.verify(storeAppMetrics)
                .recordDeletionDuration(anyLong());
    }

    // ============================================================
    // 11. SUCCESSFUL PUBLIC SHARED DOWNLOAD
    // ============================================================

    @Test
    void shouldSuccessfullyDownloadActiveObjectThroughSharedLink()
            throws IOException {

        // Arrange

        // Public downloads require an ACTIVE object,
        // but they do not require an owner ID.
        when(objectRepository.findByIdAndStatus(
                objectId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(storedObject));

        // The common download pipeline verifies the stored checksum.
        when(storageService.calculateChecksum(objectId))
                .thenReturn("a".repeat(64));

        // Mock the resource representing the stored file.
        Resource resource = mock(Resource.class);

        when(storageService.load(objectId))
                .thenReturn(resource);


        // Act

        ObjectDownload download = objectService.downloadShared(objectId);


        // Assert

        assertNotNull(download);

        // Verify that the public lookup checks ACTIVE status.
        verify(objectRepository).findByIdAndStatus(
                objectId,
                ObjectStatus.ACTIVE
        );

        // Verify that the normal local download pipeline was reused.
        verify(storageService).calculateChecksum(objectId);

        verify(storageService).load(objectId);

        // Public download must not use the owner-restricted lookup.
        verify(objectRepository, never())
                .findByIdAndOwnerIdAndStatus(
                        any(UUID.class),
                        any(UUID.class),
                        any(ObjectStatus.class)
                );

        // A local object must not trigger distributed downloading.
        verifyNoInteractions(distributedDownloadService);
    }


    // ============================================================
    // 12. PUBLIC DOWNLOAD REJECTS MISSING OR INACTIVE OBJECT
    // ============================================================

    @Test
    void shouldRejectSharedDownloadWhenActiveObjectDoesNotExist() {

        // Arrange

        // The repository returns empty when the object is missing
        // or is not in ACTIVE status.
        when(objectRepository.findByIdAndStatus(
                objectId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.empty());


        // Act and Assert

        assertThrows(
                ObjectNotFoundException.class,
                () -> objectService.downloadShared(objectId)
        );


        // The physical storage must never be accessed.
        verifyNoInteractions(storageService);

        verifyNoInteractions(distributedDownloadService);

        // The owner-restricted lookup must not be used.
        verify(objectRepository, never())
                .findByIdAndOwnerIdAndStatus(
                        any(UUID.class),
                        any(UUID.class),
                        any(ObjectStatus.class)
                );
    }

    // ============================================================
// 13. SUCCESSFUL DISTRIBUTED SHARED DOWNLOAD
// ============================================================

    @Test
    void shouldSuccessfullyDownloadDistributedObjectThroughSharedLink()
            throws IOException {

        // Arrange: create an ACTIVE distributed object.
        storedObject = createDistributedActiveObject();
        objectId = storedObject.getId();

        when(objectRepository.findByIdAndStatus(
                objectId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(storedObject));

        // The object is available for reconstruction.
        when(chunkAvailabilityService.assessObject(objectId))
                .thenReturn(createAvailabilityAssessment(
                        ObjectAvailabilityStatus.HEALTHY
                ));

        // Mock the reconstructed file returned by the download service.
        Resource reconstructedResource = mock(Resource.class);

        when(distributedDownloadService.download(storedObject))
                .thenReturn(reconstructedResource);


        // Act
        ObjectDownload download = objectService.downloadShared(objectId);


        // Assert
        assertNotNull(download);

        assertSame(storedObject, download.metadata());

        assertSame(reconstructedResource, download.resource());

        // Verify availability was checked before reconstruction.
        verify(chunkAvailabilityService).assessObject(objectId);

        verify(distributedDownloadService).download(storedObject);

        // Distributed downloads must not access local object storage.
        verifyNoInteractions(storageService);
    }


// ============================================================
// 14. REJECT DISTRIBUTED DOWNLOAD WHEN OBJECT IS CONFIRMED LOST
// ============================================================

    @Test
    void shouldRejectDistributedDownloadWhenObjectIsConfirmedLost() throws IOException {

        // Arrange
        storedObject = createDistributedActiveObject();
        objectId = storedObject.getId();

        when(objectRepository.findByIdAndStatus(
                objectId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(storedObject));

        when(chunkAvailabilityService.assessObject(objectId))
                .thenReturn(createAvailabilityAssessment(
                        ObjectAvailabilityStatus.CONFIRMED_LOSS
                ));


        // Act and Assert
        assertThrows(
                ObjectUnavailableException.class,
                () -> objectService.downloadShared(objectId)
        );


        // Reconstruction must not begin.
        verify(distributedDownloadService, never())
                .download(any(StoredObject.class));

        verifyNoInteractions(storageService);
    }


// ============================================================
// 15. REJECT DISTRIBUTED DOWNLOAD WHEN TEMPORARILY UNAVAILABLE
// ============================================================

    @Test
    void shouldRejectDistributedDownloadWhenObjectIsTemporarilyUnavailable() throws IOException {

        // Arrange
        storedObject = createDistributedActiveObject();
        objectId = storedObject.getId();

        when(objectRepository.findByIdAndStatus(
                objectId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(storedObject));

        when(chunkAvailabilityService.assessObject(objectId))
                .thenReturn(createAvailabilityAssessment(
                        ObjectAvailabilityStatus.TEMPORARILY_UNAVAILABLE
                ));


        // Act and Assert
        assertThrows(
                ObjectUnavailableException.class,
                () -> objectService.downloadShared(objectId)
        );


        // Reconstruction must not begin while availability is blocked.
        verify(distributedDownloadService, never())
                .download(any(StoredObject.class));

        verifyNoInteractions(storageService);
    }


// ============================================================
// 16. REJECT DISTRIBUTED DOWNLOAD WHEN NO VERIFIED COPY EXISTS
// ============================================================

    @Test
    void shouldRejectDistributedDownloadWhenNoVerifiedCopyExists() throws IOException {

        // Arrange
        storedObject = createDistributedActiveObject();
        objectId = storedObject.getId();

        when(objectRepository.findByIdAndStatus(
                objectId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(storedObject));

        when(chunkAvailabilityService.assessObject(objectId))
                .thenReturn(createAvailabilityAssessment(
                        ObjectAvailabilityStatus.NO_VERIFIED_COPY
                ));


        // Act and Assert
        assertThrows(
                ObjectUnavailableException.class,
                () -> objectService.downloadShared(objectId)
        );


        // The distributed download service must not receive the request.
        verify(distributedDownloadService, never())
                .download(any(StoredObject.class));

        verifyNoInteractions(storageService);
    }

    /**
     * Creates an availability assessment for a distributed object.
     *
     * The status determines whether ObjectService allows reconstruction.
     */
    private ObjectAvailabilityAssessment createAvailabilityAssessment(
            ObjectAvailabilityStatus status
    ) {
        return new ObjectAvailabilityAssessment(
                objectId,
                status,
                3,  // Total chunks
                3,  // Healthy chunks
                0,  // Degraded chunks
                0,  // Temporarily unavailable chunks
                0,  // Chunks without a verified copy
                0   // Confirmed lost chunks
        );
    }



    // ============================================================
// 9A. FAILED DISTRIBUTED OBJECT USES DISTRIBUTED DELETION
// ============================================================

    @Test
    void shouldDeleteFailedDistributedObjectFromAllNodes()
            throws IOException {

        // Arrange: create a distributed object that has not completed.
        storedObject = new StoredObject(
                "incomplete-upload.bin",
                "application/octet-stream",
                2048,
                ownerId,
                com.stranger.application.domain.StorageMode.DISTRIBUTED
        );

        // Simulate an upload that failed after distributing some chunks.
        storedObject.markFailed();

        objectId = storedObject.getId();

        // Prepare the deletion lease and object lookup.
        stubSuccessfulDeletionStart();

        when(objectRepository.findById(objectId))
                .thenReturn(Optional.of(storedObject));

        when(deletionCoordinatorService.completeDeletion(
                objectId,
                leaseToken
        )).thenReturn(true);

        // Act: initiate recovery deletion.
        objectService.deleteForRecovery(objectId);

        // Assert: physical deletion must reach every configured storage node
        // through the distributed deletion service.
        verify(distributedObjectDeletionService)
                .deleteObjectFromAllNodes(objectId);

        // Local filesystem deletion must never happen.
        verifyNoInteractions(storageService);

        // Database metadata is removed only after physical deletion succeeds.
        verify(deletionCoordinatorService)
                .completeDeletion(objectId, leaseToken);

        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        verify(storeAppMetrics).recordDeletionSuccess();
    }

    @Test
    void shouldDeferPhysicalDeletionWhenRagCleanupIsPending()
            throws IOException {

        when(objectRepository.findByIdAndOwnerId(objectId, ownerId))
                .thenReturn(Optional.of(storedObject));

        when(deletionCoordinatorService.beginDeletion(objectId))
                .thenReturn(Optional.of(leaseToken));

        when(deletionHeartbeatService.start(objectId, leaseToken))
                .thenReturn(heartbeatLease);

        when(ragObjectDeletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        )).thenReturn(false);

        ObjectDeletionPendingException exception = assertThrows(
                ObjectDeletionPendingException.class,
                () -> objectService.delete(objectId, ownerId)
        );

        assertTrue(exception.getMessage().contains(
                "Document indexing or Qdrant cleanup is still pending"
        ));

        // Neither local nor distributed physical data may be deleted.
        verify(storageService, never()).delete(objectId);

        verify(distributedObjectDeletionService, never())
                .deleteObjectFromAllNodes(objectId);

        // Database deletion must not be attempted.
        verify(deletionCoordinatorService, never())
                .completeDeletion(objectId, leaseToken);

        // The lease and heartbeat must still be released.
        verify(deletionCoordinatorService)
                .releaseDeletion(objectId, leaseToken);

        verify(heartbeatLease).close();

        // The initial cache eviction must happen before deferral.
        verify(metadataCacheService).evict(objectId);

        verify(storeAppMetrics).recordDeletionFailure();
        verify(storeAppMetrics, never()).recordDeletionSuccess();
    }

    @Test
    void shouldRejectOversizedImageDisguisedAsPdf() throws Exception {

        MultipartFile file = mock(MultipartFile.class);

        when(file.isEmpty()).thenReturn(false);

        when(file.getSize()).thenReturn(
                10L * 1024 * 1024 + 1
        );

        when(file.getOriginalFilename()).thenReturn("report.pdf");


        // JPEG signature, despite the PDF filename and MIME type.
        when(file.getInputStream()).thenReturn(
                new ByteArrayInputStream(
                        new byte[]{
                                (byte) 0xFF,
                                (byte) 0xD8,
                                (byte) 0xFF,
                                (byte) 0xE0
                        }
                )
        );

        assertThrows(
                InvalidUploadException.class,
                () -> objectService.upload(file, ownerId)
        );

        // Rejection must happen before creating object metadata
        // or writing anything to storage.
        verifyNoInteractions(
                objectRepository,
                storageService
        );
    }
    @Test
    void shouldPersistDetectedJpegMimeTypeWhenDeclaredContentTypeIsTooLong()
            throws Exception {

        MultipartFile file = mock(MultipartFile.class);

        byte[] jpegHeader = {
                (byte) 0xFF,
                (byte) 0xD8,
                (byte) 0xFF,
                (byte) 0xE0
        };

        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn((long) jpegHeader.length);
        when(file.getOriginalFilename()).thenReturn("report.pdf");
        when(file.getContentType()).thenReturn("x".repeat(256));

        when(file.getInputStream()).thenAnswer(
                invocation -> new ByteArrayInputStream(jpegHeader)
        );

        when(objectRepository.save(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String checksum = "a".repeat(64);

        when(storageService.store(
                any(UUID.class),
                any(java.io.InputStream.class)
        )).thenReturn(checksum);

        objectService.upload(file, ownerId);

        ArgumentCaptor<StoredObject> objectCaptor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).save(objectCaptor.capture());

        StoredObject savedObject = objectCaptor.getValue();

        assertEquals("image/jpeg", savedObject.getContentType());

        verify(aiJobService).activateLocalUploadAndQueueImageAnalysis(
                ownerId,
                savedObject.getId(),
                checksum
        );
    }


    @Test
    void shouldPersistPdfMimeTypeWhenDeclaredAsImage()
            throws Exception {

        MultipartFile file = mock(MultipartFile.class);

        byte[] pdfHeader = "%PDF-1.7"
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn((long) pdfHeader.length);
        when(file.getOriginalFilename()).thenReturn("document.jpg");
        when(file.getContentType()).thenReturn("image/jpeg");

        when(file.getInputStream()).thenAnswer(
                invocation -> new ByteArrayInputStream(pdfHeader)
        );

        when(objectRepository.save(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String checksum = "b".repeat(64);

        when(storageService.store(
                any(UUID.class),
                any(java.io.InputStream.class)
        )).thenReturn(checksum);

        objectService.upload(file, ownerId);

        ArgumentCaptor<StoredObject> objectCaptor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).save(objectCaptor.capture());

        assertEquals(
                "application/pdf",
                objectCaptor.getValue().getContentType()
        );
    }


    @Test
    void shouldAllowOversizedPdfDeclaredAsImage()
            throws Exception {

        MultipartFile file = mock(MultipartFile.class);

        byte[] pdfHeader = "%PDF-1.7"
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        when(file.isEmpty()).thenReturn(false);

        when(file.getSize()).thenReturn(
                10L * 1024 * 1024 + 1
        );

        when(file.getOriginalFilename()).thenReturn("large-document.pdf");
        when(file.getContentType()).thenReturn("image/jpeg");

        when(file.getInputStream()).thenAnswer(
                invocation -> new ByteArrayInputStream(pdfHeader)
        );

        when(objectRepository.save(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String checksum = "c".repeat(64);

        when(storageService.store(
                any(UUID.class),
                any(java.io.InputStream.class)
        )).thenReturn(checksum);

        assertDoesNotThrow(() ->
                objectService.upload(file, ownerId)
        );

        ArgumentCaptor<StoredObject> objectCaptor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).save(objectCaptor.capture());

        assertEquals(
                "application/pdf",
                objectCaptor.getValue().getContentType()
        );
    }

    @Test
    void shouldPersistCsvMimeTypeWhenContentStartsWithBm()
            throws Exception {

        MultipartFile file = mock(MultipartFile.class);

        byte[] csv = (
                "BMI,account,total\r\n" +
                        "Body Mass Index,account-1,100\r\n"
        ).getBytes(java.nio.charset.StandardCharsets.UTF_8);

        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn((long) csv.length);
        when(file.getOriginalFilename()).thenReturn("report.csv");
        when(file.getContentType()).thenReturn("text/csv");

        when(file.getInputStream()).thenAnswer(
                invocation -> new ByteArrayInputStream(csv)
        );

        when(objectRepository.save(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String checksum = "e".repeat(64);

        when(storageService.store(
                any(UUID.class),
                any(java.io.InputStream.class)
        )).thenReturn(checksum);

        objectService.upload(file, ownerId);

        ArgumentCaptor<StoredObject> objectCaptor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).save(objectCaptor.capture());

        StoredObject savedObject = objectCaptor.getValue();

        assertEquals("text/csv", savedObject.getContentType());

        verify(aiJobService).activateLocalUploadAndQueueImageAnalysis(
                ownerId,
                savedObject.getId(),
                checksum
        );
    }

    @Test
    void shouldPreserveCsvMimeTypeWhenContentStartsWithIcoSignature()
            throws Exception {

        MultipartFile file = mock(MultipartFile.class);

        byte[] content = new byte[] {
                0x00, 0x00, 0x01, 0x00,
                'n', 'a', 'm', 'e', ',',
                'v', 'a', 'l', 'u', 'e', '\r', '\n'
        };

        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn((long) content.length);
        when(file.getOriginalFilename()).thenReturn("report.csv");
        when(file.getContentType()).thenReturn("text/csv");

        when(file.getInputStream()).thenAnswer(
                invocation -> new ByteArrayInputStream(content)
        );

        when(objectRepository.save(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String checksum = "a".repeat(64);

        when(storageService.store(
                any(UUID.class),
                any(java.io.InputStream.class)
        )).thenReturn(checksum);

        objectService.upload(file, ownerId);

        ArgumentCaptor<StoredObject> captor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).save(captor.capture());

        StoredObject savedObject = captor.getValue();

        assertEquals("text/csv", savedObject.getContentType());

        verify(aiJobService).activateLocalUploadAndQueueImageAnalysis(
                ownerId,
                savedObject.getId(),
                checksum
        );
    }
    @Test
    void shouldAllowOversizedCsvStartingWithTruncatedTiffSignature()
            throws Exception {

        MultipartFile file = mock(MultipartFile.class);

        byte[] csv = {
                0x49, 0x49, 0x2A, 0x00,
                'B', 'M', 'I', ',',
                'a', 'c', 'c', 'o', 'u', 'n', 't',
                ',', 't', 'o', 't', 'a', 'l'
        };

        long size = 10L * 1024 * 1024 + 1;

        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn(size);
        when(file.getOriginalFilename()).thenReturn("report.csv");
        when(file.getContentType()).thenReturn("text/csv");

        when(file.getInputStream()).thenAnswer(
                invocation -> new ByteArrayInputStream(csv)
        );

        when(objectRepository.save(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String checksum = "d".repeat(64);

        when(storageService.store(
                any(UUID.class),
                any(java.io.InputStream.class)
        )).thenReturn(checksum);

        objectService.upload(file, ownerId);

        ArgumentCaptor<StoredObject> captor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).save(captor.capture());

        StoredObject savedObject = captor.getValue();

        assertEquals("text/csv", savedObject.getContentType());
        assertEquals(size, savedObject.getSizeBytes());

        verify(aiJobService).activateLocalUploadAndQueueImageAnalysis(
                ownerId,
                savedObject.getId(),
                checksum
        );
    }

}