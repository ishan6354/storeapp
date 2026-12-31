package com.stranger.application.ai.service;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.repository.AiJobRepository;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import com.stranger.application.ai.validation.DocumentIndexingValidator;
import com.stranger.application.authentication.domain.User;
import com.stranger.application.authentication.repository.UserRepository;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.exception.AiJobNotFoundException;
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;

import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


/**
 * Tests the business logic responsible for managing AI jobs.
 *
 * PostgreSQL repositories are mocked here.
 *
 * These tests verify:
 *
 * 1. AI job creation.
 * 2. Input-object ownership.
 * 3. Input validation.
 * 4. Job retrieval and pagination.
 * 5. Cancellation.
 * 6. Job processing.
 * 7. Progress updates.
 * 8. Completion.
 * 9. Failure handling.
 * 10. Retry scheduling.
 *
 * Actual database operations and AI model execution
 * are tested separately.
 */
@ExtendWith(MockitoExtension.class)
class AiJobServiceTest {

    // Mock the AI job repository.
    @Mock
    private AiJobRepository aiJobRepository;

    // Mock StoreApp's existing object repository.
    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private DocumentIndexVersionRepository documentIndexVersionRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private UserRepository userRepository;

    @Mock
    private RagClient ragClient;


    // Service being tested.
    private AiJobService aiJobService;


    // Consistent IDs for the test cases.
    private final UUID ownerId = UUID.randomUUID();

    private final UUID objectId = UUID.randomUUID();

    private final UUID jobId = UUID.randomUUID();


    @BeforeEach
    void setUp() {

        // Allow ordinary public-job creation in existing unit tests.
        lenient().when(userRepository.findByIdForUpdate(any(UUID.class)))
                .thenReturn(Optional.of(mock(User.class)));

        lenient().when(aiJobRepository.countActiveJobsByOwnerId(
                any(UUID.class),
                anyList(),
                anyList()
        )).thenReturn(0L);

        // Existing indexing tests run with RAG configured.
        lenient().when(ragClient.isConfigured()).thenReturn(true);

        // Construct the service with its dependencies.
        aiJobService = new AiJobService(
                aiJobRepository,
                objectRepository,
                documentIndexVersionRepository,
                eventPublisher,
                new DocumentIndexingValidator(),
                userRepository,
                ragClient
        );
    }


    // ============================================================
    // 1. SUCCESSFUL IMAGE ANALYSIS JOB CREATION
    // ============================================================

    @Test
    void shouldCreateImageAnalysisJobSuccessfully() {

        String requestPayload =
                "{\"question\":\"Describe this image\"}";

        // Create mock metadata for an existing image.
        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(storedObject.getContentType())
                .thenReturn("image/png");

        // The object belongs to the user and is ACTIVE.
        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));

        // Simulate successful persistence.
        when(aiJobRepository.save(
                ArgumentMatchers.any(AiJob.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));


        AiJob result = aiJobService.createInternalImageAnalysisJob(
                ownerId,
                objectId
        );


        // Verify the created job.
        assertNotNull(result);

        assertNotNull(result.getId());

        assertEquals(ownerId, result.getOwnerId());

        assertEquals(
                AiJobType.IMAGE_ANALYSIS,
                result.getJobType()
        );

        assertEquals(
                AiJobStatus.QUEUED,
                result.getStatus()
        );

        assertEquals(objectId, result.getInputObjectId());

        assertEquals("{}", result.getRequestPayload());

        assertEquals(0, result.getProgressPercent());

        assertEquals(0, result.getAttemptCount());

        assertEquals(3, result.getMaxAttempts());


        // Verify ownership and status were checked.
        verify(objectRepository).findForAiJobCreation(
                objectId,
                ownerId
        );

        // Verify that the job was persisted.
        verify(aiJobRepository).save(
                ArgumentMatchers.any(AiJob.class)
        );

        verifyNoInteractions(userRepository);

        verify(aiJobRepository, never()).countActiveJobsByOwnerId(
                any(UUID.class),
                anyList(),
                anyList()
        );
    }

    @Test
    void shouldActivateUploadedImageAndQueueInternalAnalysis() {

        StoredObject image = new StoredObject(
                "cat.png",
                "image/png",
                2048,
                ownerId
        );

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(image));

        when(objectRepository.saveAndFlush(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        when(aiJobRepository.save(any(AiJob.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String checksum = "c".repeat(64);

        StoredObject result =
                aiJobService.activateLocalUploadAndQueueImageAnalysis(
                        ownerId,
                        objectId,
                        checksum
                );

        assertSame(image, result);

        assertEquals(ObjectStatus.ACTIVE, result.getStatus());
        assertEquals(checksum, result.getChecksumSha256());

        ArgumentCaptor<AiJob> jobCaptor =
                ArgumentCaptor.forClass(AiJob.class);

        verify(aiJobRepository).save(jobCaptor.capture());

        AiJob analysisJob = jobCaptor.getValue();

        assertEquals(AiJobType.IMAGE_ANALYSIS, analysisJob.getJobType());
        assertEquals(AiJobStatus.QUEUED, analysisJob.getStatus());
        assertEquals(objectId, analysisJob.getInputObjectId());
        assertEquals(ownerId, analysisJob.getOwnerId());

        verify(objectRepository, times(2))
                .findForAiJobCreation(objectId, ownerId);
    }

    @Test
    void shouldNotQueueAnalysisForNonImageUpload() {

        StoredObject document = new StoredObject(
                "notes.txt",
                "text/plain",
                1024,
                ownerId
        );

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(document));

        when(objectRepository.saveAndFlush(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        StoredObject result =
                aiJobService.activateLocalUploadAndQueueImageAnalysis(
                        ownerId,
                        objectId,
                        "d".repeat(64)
                );

        assertEquals(ObjectStatus.ACTIVE, result.getStatus());

        verify(aiJobRepository, never()).save(any(AiJob.class));

        verify(objectRepository, times(1))
                .findForAiJobCreation(objectId, ownerId);
    }
    @Test
    void shouldNotQueueAnalysisForCsvStartingWithBm() {

        StoredObject csv = new StoredObject(
                "report.csv",
                "text/csv",
                1024,
                ownerId
        );

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(csv));

        when(objectRepository.saveAndFlush(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        StoredObject result =
                aiJobService.activateLocalUploadAndQueueImageAnalysis(
                        ownerId,
                        objectId,
                        "f".repeat(64)
                );

        assertEquals(ObjectStatus.ACTIVE, result.getStatus());
        assertEquals("text/csv", result.getContentType());

        verify(aiJobRepository, never()).save(any(AiJob.class));

        verify(objectRepository, times(1))
                .findForAiJobCreation(objectId, ownerId);
    }

    @Test
    void shouldRejectActivationWhenObjectIsNotUploading() {

        StoredObject image = new StoredObject(
                "already-active.png",
                "image/png",
                2048,
                ownerId
        );

        image.markActive("e".repeat(64));

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(image));

        assertThrows(
                ObjectStateConflictException.class,
                () -> aiJobService.activateLocalUploadAndQueueImageAnalysis(
                        ownerId,
                        objectId,
                        "f".repeat(64)
                )
        );

        assertEquals(ObjectStatus.ACTIVE, image.getStatus());
        assertEquals("e".repeat(64), image.getChecksumSha256());

        verify(objectRepository, never())
                .saveAndFlush(any(StoredObject.class));

        verifyNoInteractions(aiJobRepository);
    }


    // ============================================================
    // 2. REJECT MISSING OWNER
    // ============================================================

    @Test
    void shouldRejectJobCreationWithoutOwner() {

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        null,
                        AiJobType.IMAGE_GENERATION,
                        null,
                        "{}"
                )
        );

        // No repository operations should occur.
        verifyNoInteractions(
                aiJobRepository,
                objectRepository
        );
    }


    // ============================================================
    // 3. REJECT MISSING JOB TYPE
    // ============================================================

    @Test
    void shouldRejectJobCreationWithoutJobType() {

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        null,
                        null,
                        "{}"
                )
        );

        verifyNoInteractions(
                aiJobRepository,
                objectRepository
        );
    }


    // ============================================================
    // 4. REJECT IMAGE ANALYSIS WITHOUT INPUT OBJECT
    // ============================================================

    @Test
    void shouldRejectImageAnalysisWithoutInputObject() {

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createInternalImageAnalysisJob(
                        ownerId,
                        null
                )
        );

        // No database operation should occur.
        verifyNoInteractions(
                aiJobRepository,
                objectRepository
        );
    }


    @Test
    void shouldAdmitPublicJobWhenBelowActiveJobLimit() {

        List<AiJobType> publicTypes = List.of(
                AiJobType.DOCUMENT_INDEXING,
                AiJobType.RAG_QUESTION,
                AiJobType.IMAGE_GENERATION
        );

        List<AiJobStatus> activeStatuses = List.of(
                AiJobStatus.QUEUED,
                AiJobStatus.RUNNING,
                AiJobStatus.CANCELLING
        );

        when(aiJobRepository.countActiveJobsByOwnerId(
                ownerId,
                publicTypes,
                activeStatuses
        )).thenReturn(4L);

        when(aiJobRepository.save(any(AiJob.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        AiJob createdJob = aiJobService.createJob(
                ownerId,
                AiJobType.RAG_QUESTION,
                null,
                "{}"
        );

        assertNotNull(createdJob);
        assertEquals(AiJobType.RAG_QUESTION, createdJob.getJobType());
        assertEquals(AiJobStatus.QUEUED, createdJob.getStatus());

        // Verify locking happens before counting and saving.
        InOrder order = inOrder(userRepository, aiJobRepository);

        order.verify(userRepository).findByIdForUpdate(ownerId);

        order.verify(aiJobRepository).countActiveJobsByOwnerId(
                ownerId,
                publicTypes,
                activeStatuses
        );

        order.verify(aiJobRepository).save(any(AiJob.class));
    }

    @Test
    void shouldRejectPublicJobWhenActiveJobLimitReached() {

        when(aiJobRepository.countActiveJobsByOwnerId(
                eq(ownerId),
                anyList(),
                anyList()
        )).thenReturn(5L);

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.RAG_QUESTION,
                        null,
                        "{}"
                )
        );

        assertEquals(429, exception.getStatusCode().value());

        verify(userRepository).findByIdForUpdate(ownerId);

        verify(aiJobRepository).countActiveJobsByOwnerId(
                eq(ownerId),
                anyList(),
                anyList()
        );

        // A rejected request must never create a job.
        verify(aiJobRepository, never()).save(any(AiJob.class));

        verifyNoInteractions(documentIndexVersionRepository);
    }


    // ============================================================
    // 5. REJECT DOCUMENT INDEXING WITHOUT INPUT OBJECT
    // ============================================================

    @Test
    void shouldRejectDocumentIndexingWithoutInputObject() {

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.DOCUMENT_INDEXING,
                        null,
                        "{}"
                )
        );

        verifyNoInteractions(
                aiJobRepository,
                objectRepository
        );
    }


    // ============================================================
    // 6. REJECT AN OBJECT NOT OWNED BY THE USER
    // ============================================================

    @Test
    void shouldRejectInputObjectNotOwnedByUser() {

        // The ownership query returns no matching object.
        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.empty());


        assertThrows(
                ObjectNotFoundException.class,
                () -> aiJobService.createInternalImageAnalysisJob(
                        ownerId,
                        objectId
                )
        );


        // No job should be created.
        verifyNoInteractions(aiJobRepository);
    }


    // ============================================================
    // 7. REJECT NON-IMAGE INPUT FOR IMAGE ANALYSIS
    // ============================================================

    @Test
    void shouldRejectNonImageObjectForImageAnalysis() {

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        // This object is a PDF, not an image.
        when(storedObject.getContentType())
                .thenReturn("application/pdf");

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));


        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createInternalImageAnalysisJob(
                        ownerId,
                        objectId
                )
        );


        verifyNoInteractions(aiJobRepository);
    }


    // ============================================================
    // 8. CREATE IMAGE GENERATION JOB WITHOUT INPUT OBJECT
    // ============================================================

    @Test
    void shouldCreateImageGenerationJobWithoutInputObject() {

        String requestPayload =
                "{\"prompt\":\"A mountain landscape\"}";

        when(aiJobRepository.save(
                ArgumentMatchers.any(AiJob.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));


        AiJob result = aiJobService.createJob(
                ownerId,
                AiJobType.IMAGE_GENERATION,
                null,
                requestPayload
        );


        assertEquals(
                AiJobType.IMAGE_GENERATION,
                result.getJobType()
        );

        assertEquals(
                AiJobStatus.QUEUED,
                result.getStatus()
        );

        assertNull(result.getInputObjectId());

        assertEquals(requestPayload, result.getRequestPayload());


        // Image generation does not require an existing input object.
        verifyNoInteractions(objectRepository);

        verify(aiJobRepository).save(
                ArgumentMatchers.any(AiJob.class)
        );
    }


    // ============================================================
    // 9. RETRIEVE USER-OWNED JOB
    // ============================================================

    @Test
    void shouldRetrieveJobBelongingToUser() {

        AiJob job = createQueuedJob();

        when(aiJobRepository.findByIdAndOwnerId(job.getId(), ownerId))
                .thenReturn(Optional.of(job));


        AiJob result = aiJobService.getJob(
                job.getId(),
                ownerId
        );


        assertSame(job, result);

        assertEquals(ownerId, result.getOwnerId());

        verify(aiJobRepository).findByIdAndOwnerId(
                job.getId(),
                ownerId
        );
    }


    // ============================================================
    // 10. PREVENT ACCESS TO ANOTHER USER'S JOB
    // ============================================================

    @Test
    void shouldRejectJobNotOwnedByUser() {

        when(aiJobRepository.findByIdAndOwnerId(jobId, ownerId))
                .thenReturn(Optional.empty());


        assertThrows(
                AiJobNotFoundException.class,
                () -> aiJobService.getJob(jobId, ownerId)
        );
    }

    @Test
    void shouldHideInternalJobFromPublicRetrieval() {

        AiJob internalJob = new AiJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                objectId,
                "{}",
                3
        );

        when(aiJobRepository.findByIdAndOwnerId(
                internalJob.getId(),
                ownerId
        )).thenReturn(Optional.of(internalJob));

        assertThrows(
                AiJobNotFoundException.class,
                () -> aiJobService.getJob(
                        internalJob.getId(),
                        ownerId
                )
        );
    }


    // ============================================================
    // 11. LIST USER JOBS
    // ============================================================

    @Test
    void shouldListUserJobsWithPagination() {

        List<AiJob> jobs = List.of(
                createQueuedJob(),
                createQueuedJob()
        );

        Page<AiJob> expectedPage = new PageImpl<>(
                jobs,
                PageRequest.of(0, 20),
                jobs.size()
        );

        when(aiJobRepository
                .findAllByOwnerIdAndJobTypeNotInOrderByCreatedAtDesc(
                        eq(ownerId),
                        eq(List.of(
                                AiJobType.IMAGE_ANALYSIS,
                                AiJobType.IMAGE_INDEXING
                        )),
                        any(PageRequest.class)
                )).thenReturn(expectedPage);


        Page<AiJob> result = aiJobService.listJobs(
                ownerId,
                0,
                20
        );


        assertEquals(2, result.getTotalElements());

        assertEquals(20, result.getSize());

        assertEquals(0, result.getNumber());


        verify(aiJobRepository)
                .findAllByOwnerIdAndJobTypeNotInOrderByCreatedAtDesc(
                        ownerId,
                        List.of(
                                AiJobType.IMAGE_ANALYSIS,
                                AiJobType.IMAGE_INDEXING
                        ),
                        PageRequest.of(0, 20)
                );
    }


    // ============================================================
    // 12. REJECT INVALID PAGINATION
    // ============================================================

    @Test
    void shouldRejectInvalidPageSize() {

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.listJobs(
                        ownerId,
                        0,
                        1000
                )
        );

        verifyNoInteractions(aiJobRepository);
    }


    // ============================================================
    // 13. COUNT JOBS BY STATUS
    // ============================================================

    @Test
    void shouldCountJobsByStatus() {

        when(aiJobRepository.countByOwnerIdAndStatus(
                ownerId,
                AiJobStatus.RUNNING
        )).thenReturn(3L);


        long result = aiJobService.countJobs(
                ownerId,
                AiJobStatus.RUNNING
        );


        assertEquals(3L, result);
    }


    // ============================================================
    // 14. CANCEL QUEUED JOB
    // ============================================================

    @Test
    void shouldCancelQueuedJob() {

        AiJob job = createQueuedJob();

        when(aiJobRepository.findByIdAndOwnerIdForUpdate(job.getId(), ownerId))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job))
                .thenReturn(job);


        AiJob result = aiJobService.cancelJob(
                job.getId(),
                ownerId
        );


        assertEquals(
                AiJobStatus.CANCELLED,
                result.getStatus()
        );

        assertNotNull(result.getCancelledAt());

        verify(aiJobRepository).save(job);
    }

    @Test
    void shouldPreventPublicCancellationOfInternalJob() {

        AiJob internalJob = new AiJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                objectId,
                "{}",
                3
        );

        when(aiJobRepository.findByIdAndOwnerIdForUpdate(
                internalJob.getId(),
                ownerId
        )).thenReturn(Optional.of(internalJob));

        assertThrows(
                AiJobNotFoundException.class,
                () -> aiJobService.cancelJob(
                        internalJob.getId(),
                        ownerId
                )
        );

        verify(aiJobRepository, never()).save(any(AiJob.class));
    }



    @Test
    void shouldScheduleCleanupWhenQueuedRagJobIsCancelled() {

        AiJob job = new AiJob(
                ownerId,
                AiJobType.DOCUMENT_INDEXING,
                objectId,
                "{}",
                3
        );

        DocumentIndexVersion manifest = createRagManifest(job);

        when(aiJobRepository.findByIdAndOwnerIdForUpdate(
                job.getId(),
                ownerId
        )).thenReturn(Optional.of(job));

        when(documentIndexVersionRepository.findByAiJobIdForUpdate(
                job.getId()
        )).thenReturn(Optional.of(manifest));

        when(aiJobRepository.save(job)).thenReturn(job);

        AiJob result = aiJobService.cancelJob(job.getId(), ownerId);

        assertEquals(AiJobStatus.CANCELLED, result.getStatus());
        assertEquals(DocumentIndexStatus.FAILED, manifest.getStatus());

        verify(documentIndexVersionRepository).save(manifest);
    }

    @Test
    void shouldCancelLegacyQueuedRagJobWhenManifestIsMissing() {

        AiJob job = new AiJob(
                ownerId,
                AiJobType.DOCUMENT_INDEXING,
                objectId,
                "{}",
                3
        );

        when(aiJobRepository.findByIdAndOwnerIdForUpdate(
                job.getId(),
                ownerId
        )).thenReturn(Optional.of(job));

        when(documentIndexVersionRepository.findByAiJobIdForUpdate(
                job.getId()
        )).thenReturn(Optional.empty());

        when(aiJobRepository.save(job)).thenReturn(job);

        AiJob result = aiJobService.cancelJob(
                job.getId(),
                ownerId
        );

        assertEquals(AiJobStatus.CANCELLED, result.getStatus());
        assertNotNull(result.getCancelledAt());

        verify(documentIndexVersionRepository)
                .findByAiJobIdForUpdate(job.getId());

        verify(documentIndexVersionRepository, never())
                .save(any(DocumentIndexVersion.class));

        verify(aiJobRepository).save(job);
    }


    @Test
    void shouldNotScheduleCleanupWhenRunningRagCancellationIsOnlyRequested() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.DOCUMENT_INDEXING,
                token
        );

        when(aiJobRepository.findByIdAndOwnerIdForUpdate(
                job.getId(),
                ownerId
        )).thenReturn(Optional.of(job));

        when(aiJobRepository.save(job)).thenReturn(job);

        AiJob result = aiJobService.cancelJob(job.getId(), ownerId);

        assertEquals(AiJobStatus.CANCELLING, result.getStatus());

        verify(documentIndexVersionRepository, never())
                .findByAiJobIdForUpdate(job.getId());

        verify(documentIndexVersionRepository, never()).save(
                any(DocumentIndexVersion.class)
        );
    }


    @Test
    void shouldScheduleCleanupAfterRagCancellationIsAcknowledged() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.DOCUMENT_INDEXING,
                token
        );

        job.cancel();

        DocumentIndexVersion manifest = createRagManifest(job);

        when(aiJobRepository.findByIdForUpdate(job.getId()))
                .thenReturn(Optional.of(job));

        when(documentIndexVersionRepository.findByAiJobIdForUpdate(
                job.getId()
        )).thenReturn(Optional.of(manifest));

        when(aiJobRepository.save(job)).thenReturn(job);

        AiJob result = aiJobService.acknowledgeCancellation(
                job.getId(),
                token
        );

        assertEquals(AiJobStatus.CANCELLED, result.getStatus());
        assertEquals(DocumentIndexStatus.FAILED, manifest.getStatus());

        verify(documentIndexVersionRepository).save(manifest);
    }


    // ============================================================

    // ============================================================
    // OBJECT-SCOPED DOCUMENT INDEXING CANCELLATION
    // ============================================================

    @Test
    void shouldCancelQueuedIndexingJobsWhenObjectIsDeleted() {

        AiJob job = new AiJob(
                ownerId,
                AiJobType.DOCUMENT_INDEXING,
                objectId,
                "{}",
                3
        );

        DocumentIndexVersion manifest = createRagManifest(job);

        when(aiJobRepository
                .findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
                        ownerId,
                        objectId,
                        List.of(
                                AiJobType.DOCUMENT_INDEXING,
                                AiJobType.IMAGE_INDEXING,
                                AiJobType.IMAGE_ANALYSIS
                        )
                )).thenReturn(List.of(job));

        when(documentIndexVersionRepository.findByAiJobIdForUpdate(
                job.getId()
        )).thenReturn(Optional.of(manifest));

        when(aiJobRepository.save(job)).thenReturn(job);

        boolean allJobsStopped =
                aiJobService.cancelAiJobsForObject(
                        ownerId,
                        objectId
                );

        assertTrue(allJobsStopped);
        assertEquals(AiJobStatus.CANCELLED, job.getStatus());
        assertEquals(DocumentIndexStatus.FAILED, manifest.getStatus());

        verify(aiJobRepository).save(job);
        verify(documentIndexVersionRepository).save(manifest);
    }


    @Test
    void shouldRequestCancellationOfRunningIndexingJobsWhenObjectIsDeleted() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.DOCUMENT_INDEXING,
                token
        );

        when(aiJobRepository
                .findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
                        ownerId,
                        objectId,
                        List.of(
                                AiJobType.DOCUMENT_INDEXING,
                                AiJobType.IMAGE_INDEXING,
                                AiJobType.IMAGE_ANALYSIS
                        )
                )).thenReturn(List.of(job));

        when(aiJobRepository.save(job)).thenReturn(job);

        boolean allJobsStopped =
                aiJobService.cancelAiJobsForObject(
                        ownerId,
                        objectId
                );

        assertFalse(allJobsStopped);
        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        // Cleanup must wait for worker acknowledgement.
        verify(documentIndexVersionRepository, never())
                .findByAiJobIdForUpdate(job.getId());

        verify(documentIndexVersionRepository, never())
                .save(any(DocumentIndexVersion.class));

        verify(aiJobRepository).save(job);
    }


    @Test
    void shouldWaitForAlreadyCancellingIndexingJobs() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.DOCUMENT_INDEXING,
                token
        );

        job.cancel();

        when(aiJobRepository
                .findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
                        ownerId,
                        objectId,
                        List.of(
                                AiJobType.DOCUMENT_INDEXING,
                                AiJobType.IMAGE_INDEXING,
                                AiJobType.IMAGE_ANALYSIS
                        )
                )).thenReturn(List.of(job));

        boolean allJobsStopped =
                aiJobService.cancelAiJobsForObject(
                        ownerId,
                        objectId
                );

        assertFalse(allJobsStopped);
        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        verify(aiJobRepository, never()).save(job);
    }


    @Test
    void shouldAllowDeletionWhenObjectHasNoIndexingJobs() {

        when(aiJobRepository
                .findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
                        ownerId,
                        objectId,
                        List.of(
                                AiJobType.DOCUMENT_INDEXING,
                                AiJobType.IMAGE_INDEXING,
                                AiJobType.IMAGE_ANALYSIS
                        )
                )).thenReturn(List.of());

        boolean allJobsStopped =
                aiJobService.cancelAiJobsForObject(
                        ownerId,
                        objectId
                );

        assertTrue(allJobsStopped);

        verify(aiJobRepository, never()).save(any(AiJob.class));
        verify(documentIndexVersionRepository, never())
                .findByAiJobIdForUpdate(any(UUID.class));
    }

    @Test
    void shouldCancelQueuedImageAnalysisJobWhenObjectIsDeleted() {

        AiJob job = new AiJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                objectId,
                "{}",
                3
        );

        when(aiJobRepository
                .findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
                        ownerId,
                        objectId,
                        List.of(
                                AiJobType.DOCUMENT_INDEXING,
                                AiJobType.IMAGE_INDEXING,
                                AiJobType.IMAGE_ANALYSIS
                        )
                )).thenReturn(List.of(job));

        when(aiJobRepository.save(job)).thenReturn(job);

        boolean allJobsStopped =
                aiJobService.cancelAiJobsForObject(
                        ownerId,
                        objectId
                );

        assertTrue(allJobsStopped);
        assertEquals(AiJobStatus.CANCELLED, job.getStatus());

        verify(aiJobRepository).save(job);

        // Image analysis jobs do not have document-indexing manifests.
        verify(documentIndexVersionRepository, never())
                .findByAiJobIdForUpdate(job.getId());
    }


    @Test
    void shouldWaitForRunningImageAnalysisJobCancellationWhenObjectIsDeleted() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.IMAGE_ANALYSIS,
                token
        );

        when(aiJobRepository
                .findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
                        ownerId,
                        objectId,
                        List.of(
                                AiJobType.DOCUMENT_INDEXING,
                                AiJobType.IMAGE_INDEXING,
                                AiJobType.IMAGE_ANALYSIS
                        )
                )).thenReturn(List.of(job));

        when(aiJobRepository.save(job)).thenReturn(job);

        boolean allJobsStopped =
                aiJobService.cancelAiJobsForObject(
                        ownerId,
                        objectId
                );

        assertFalse(allJobsStopped);
        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        verify(aiJobRepository).save(job);

        // Object deletion must wait for the image worker to acknowledge.
        verify(documentIndexVersionRepository, never())
                .findByAiJobIdForUpdate(job.getId());
    }


    // 15. REJECT CANCELLATION OF COMPLETED JOB
    // ============================================================

    @Test
    void shouldRejectCancellationOfCompletedJob() {

        AiJob job = createCompletedJob();

        when(aiJobRepository.findByIdAndOwnerIdForUpdate(job.getId(), ownerId))
                .thenReturn(Optional.of(job));


        assertThrows(
                ObjectStateConflictException.class,
                () -> aiJobService.cancelJob(
                        job.getId(),
                        ownerId
                )
        );


        verify(aiJobRepository, never()).save(job);
    }


    // ============================================================
    // 16. FIND NEXT QUEUED JOB
    // ============================================================

    @Test
    void shouldFindNextQueuedJob() {

        AiJob job = createQueuedJob();

        when(aiJobRepository
                .findFirstByStatusAndAvailableAtLessThanEqualOrderByCreatedAtAsc(
                        eq(AiJobStatus.QUEUED),
                        any(Instant.class)
                )).thenReturn(Optional.of(job));


        Optional<AiJob> result =
                aiJobService.findNextQueuedJob();


        assertTrue(result.isPresent());

        assertSame(job, result.get());
    }


    // ============================================================
    // 17. START QUEUED JOB
    // ============================================================

    @Test
    void shouldStartQueuedJob() {

        AiJob job = createQueuedJob();

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job))
                .thenReturn(job);


        AiJob result = aiJobService.startJob(job.getId());


        assertEquals(
                AiJobStatus.RUNNING,
                result.getStatus()
        );

        assertEquals(1, result.getAttemptCount());

        assertEquals(
                "Processing started",
                result.getStatusMessage()
        );


        verify(aiJobRepository).save(job);
    }


    // ============================================================
    // 18. UPDATE JOB PROGRESS
    // ============================================================

    @Test
    void shouldUpdateRunningJobProgress() {

        AiJob job = createRunningJob();

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job))
                .thenReturn(job);


        AiJob result = aiJobService.updateProgress(
                job.getId(),
                50,
                "Analysing image"
        );


        assertEquals(50, result.getProgressPercent());

        assertEquals(
                "Analysing image",
                result.getStatusMessage()
        );
    }


    // ============================================================
    // 19. REJECT INVALID PROGRESS
    // ============================================================

    @Test
    void shouldRejectProgressAbove100() {

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.updateProgress(
                        jobId,
                        120,
                        "Processing"
                )
        );

        // Validation occurs before job retrieval.
        verifyNoInteractions(aiJobRepository);
    }


    // ============================================================
    // 20. COMPLETE TEXT-BASED AI JOB
    // ============================================================

    @Test
    void shouldCompleteRagQuestionJob() {

        AiJob job = createRunningJob(AiJobType.RAG_QUESTION);

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job))
                .thenReturn(job);

        String answer =
                "{\"answer\":\"The document describes distributed storage.\"}";


        AiJob result = aiJobService.completeJob(
                job.getId(),
                null,
                answer
        );


        assertEquals(
                AiJobStatus.COMPLETED,
                result.getStatus()
        );

        assertEquals(100, result.getProgressPercent());

        assertEquals(answer, result.getResultPayload());

        assertNotNull(result.getCompletedAt());
    }


    // ============================================================

    // ============================================================
    // ATOMIC VLM COMPLETION AND IMAGE INDEXING CREATION
    // ============================================================

    @Test
    void shouldCompleteVlmAndQueueImageIndexingAtomically() {

        UUID leaseToken = UUID.randomUUID();

        AiJob parentJob = createRunningJobWithLease(
                AiJobType.IMAGE_ANALYSIS,
                leaseToken
        );

        String description =
                "A cat sitting beside a window.";

        String checksum = "c".repeat(64);

        StoredObject image = mock(StoredObject.class);

        when(image.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(image.getContentType())
                .thenReturn("image/png");

        when(image.getChecksumSha256())
                .thenReturn(checksum);

        when(aiJobRepository.findById(parentJob.getId()))
                .thenReturn(Optional.of(parentJob));

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(image));

        when(aiJobRepository.findByIdForUpdate(parentJob.getId()))
                .thenReturn(Optional.of(parentJob));

        when(aiJobRepository.save(any(AiJob.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        when(documentIndexVersionRepository.save(
                any(DocumentIndexVersion.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));


        AiJob result =
                aiJobService.completeImageAnalysisAndQueueIndexing(
                        parentJob.getId(),
                        leaseToken,
                        description
                );


        // Verify VLM parent completion.
        assertEquals(AiJobStatus.COMPLETED, result.getStatus());
        assertEquals(description, result.getResultPayload());

        // Find the newly created child job.
        ArgumentCaptor<AiJob> jobCaptor =
                ArgumentCaptor.forClass(AiJob.class);

        verify(aiJobRepository, times(2))
                .save(jobCaptor.capture());

        AiJob childJob = jobCaptor.getAllValues()
                .stream()
                .filter(job ->
                        job.getJobType() == AiJobType.IMAGE_INDEXING
                )
                .findFirst()
                .orElseThrow();

        assertEquals(AiJobStatus.QUEUED, childJob.getStatus());
        assertEquals(ownerId, childJob.getOwnerId());
        assertEquals(objectId, childJob.getInputObjectId());

        assertEquals(
                "{\"sourceAnalysisJobId\":\"" + parentJob.getId() + "\"}",
                childJob.getRequestPayload()
        );

        // Verify IMAGE manifest creation.
        ArgumentCaptor<DocumentIndexVersion> manifestCaptor =
                ArgumentCaptor.forClass(DocumentIndexVersion.class);

        verify(documentIndexVersionRepository)
                .save(manifestCaptor.capture());

        DocumentIndexVersion manifest = manifestCaptor.getValue();

        assertEquals(DocumentSourceType.IMAGE, manifest.getSourceType());
        assertEquals(childJob.getId(), manifest.getAiJobId());
        assertEquals(objectId, manifest.getObjectId());
        assertEquals(checksum, manifest.getDocumentChecksum());
    }

    @Test
    void shouldCompleteVlmWithoutQueueingImageIndexingWhenRagIsUnavailable() {

        UUID leaseToken = UUID.randomUUID();

        AiJob parentJob = createRunningJobWithLease(
                AiJobType.IMAGE_ANALYSIS,
                leaseToken
        );

        String description = "A cat sitting beside a window.";

        StoredObject image = mock(StoredObject.class);

        when(image.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(image.getContentType())
                .thenReturn("image/png");

        when(image.getChecksumSha256())
                .thenReturn("c".repeat(64));

        when(aiJobRepository.findById(parentJob.getId()))
                .thenReturn(Optional.of(parentJob));

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(image));

        when(aiJobRepository.findByIdForUpdate(parentJob.getId()))
                .thenReturn(Optional.of(parentJob));

        when(aiJobRepository.save(any(AiJob.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        // Simulate RAG being unavailable.
        when(ragClient.isConfigured()).thenReturn(false);

        AiJob result =
                aiJobService.completeImageAnalysisAndQueueIndexing(
                        parentJob.getId(),
                        leaseToken,
                        description
                );

        // VLM completion must still succeed.
        assertEquals(AiJobStatus.COMPLETED, result.getStatus());
        assertEquals(description, result.getResultPayload());

        // Only the parent VLM job should have been saved.
        verify(aiJobRepository, times(1))
                .save(any(AiJob.class));

        // No IMAGE_INDEXING child or manifest should be created.
        verify(documentIndexVersionRepository, never())
                .save(any(DocumentIndexVersion.class));
    }


    @Test
    void shouldRejectVlmCompletionWhenLeaseIsInvalid() {

        UUID validLeaseToken = UUID.randomUUID();
        UUID invalidLeaseToken = UUID.randomUUID();

        AiJob parentJob = createRunningJobWithLease(
                AiJobType.IMAGE_ANALYSIS,
                validLeaseToken
        );

        StoredObject image = mock(StoredObject.class);

        when(image.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(image.getContentType())
                .thenReturn("image/png");

        when(image.getChecksumSha256())
                .thenReturn("d".repeat(64));

        when(aiJobRepository.findById(parentJob.getId()))
                .thenReturn(Optional.of(parentJob));

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(image));

        when(aiJobRepository.findByIdForUpdate(parentJob.getId()))
                .thenReturn(Optional.of(parentJob));


        assertThrows(
                AiJobLeaseLostException.class,
                () -> aiJobService.completeImageAnalysisAndQueueIndexing(
                        parentJob.getId(),
                        invalidLeaseToken,
                        "A test image description."
                )
        );


        assertEquals(AiJobStatus.RUNNING, parentJob.getStatus());

        verify(aiJobRepository, never())
                .save(any(AiJob.class));

        verify(documentIndexVersionRepository, never())
                .save(any(DocumentIndexVersion.class));
    }

    // 21. IMAGE GENERATION REQUIRES OUTPUT OBJECT
    // ============================================================

    @Test
    void shouldRequireOutputObjectForImageGeneration() {

        AiJob job = createRunningJob(AiJobType.IMAGE_GENERATION);

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));


        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.completeJob(
                        job.getId(),
                        null,
                        null
                )
        );


        // The job should remain RUNNING.
        assertEquals(
                AiJobStatus.RUNNING,
                job.getStatus()
        );

        verify(aiJobRepository, never()).save(job);
    }


    // ============================================================
    // 22. VALIDATE GENERATED OUTPUT OWNERSHIP
    // ============================================================

    @Test
    void shouldValidateOwnershipOfGeneratedOutput() {

        AiJob job = createRunningJob(AiJobType.IMAGE_GENERATION);

        UUID outputObjectId = UUID.randomUUID();

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        // The output object does not belong to this user.
        when(objectRepository.findByIdAndOwnerIdAndStatus(
                outputObjectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.empty());


        assertThrows(
                ObjectNotFoundException.class,
                () -> aiJobService.completeJob(
                        job.getId(),
                        outputObjectId,
                        null
                )
        );


        // The job must not be marked completed.
        assertEquals(
                AiJobStatus.RUNNING,
                job.getStatus()
        );

        verify(aiJobRepository, never()).save(job);
    }


    // ============================================================
    // 23. SUCCESSFULLY COMPLETE IMAGE GENERATION
    // ============================================================

    @Test
    void shouldCompleteImageGenerationWithStoredOutput() {

        AiJob job = createRunningJob(AiJobType.IMAGE_GENERATION);

        UUID outputObjectId = UUID.randomUUID();

        StoredObject outputObject = mock(StoredObject.class);

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        when(objectRepository.findByIdAndOwnerIdAndStatus(
                outputObjectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(outputObject));

        when(aiJobRepository.save(job))
                .thenReturn(job);


        AiJob result = aiJobService.completeJob(
                job.getId(),
                outputObjectId,
                null
        );


        assertEquals(
                AiJobStatus.COMPLETED,
                result.getStatus()
        );

        assertEquals(
                outputObjectId,
                result.getOutputObjectId()
        );

        assertEquals(100, result.getProgressPercent());


        verify(objectRepository).findByIdAndOwnerIdAndStatus(
                outputObjectId,
                ownerId,
                ObjectStatus.ACTIVE
        );
    }


    // ============================================================
    // 24. MARK JOB AS FAILED
    // ============================================================

    @Test
    void shouldMarkRunningJobAsFailed() {

        AiJob job = createRunningJob();

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job))
                .thenReturn(job);


        AiJob result = aiJobService.failJob(
                job.getId(),
                "MODEL_UNAVAILABLE",
                "The local model service is unavailable."
        );


        assertEquals(
                AiJobStatus.FAILED,
                result.getStatus()
        );

        assertEquals(
                "MODEL_UNAVAILABLE",
                result.getErrorCode()
        );

        assertEquals(
                "The local model service is unavailable.",
                result.getErrorMessage()
        );
    }


    @Test
    void shouldScheduleRagManifestCleanupWhenJobIsFailedDirectly() {

        AiJob job = createRunningJob(AiJobType.DOCUMENT_INDEXING);

        DocumentIndexVersion manifest = new DocumentIndexVersion(
                ownerId,
                objectId,
                job.getId(),
                "a".repeat(64),
                DocumentSourceType.DOCUMENT
        );

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        when(documentIndexVersionRepository.findByAiJobIdForUpdate(
                job.getId()
        )).thenReturn(Optional.of(manifest));

        when(aiJobRepository.save(job))
                .thenReturn(job);

        AiJob result = aiJobService.failJob(
                job.getId(),
                "RAG_INDEXING_FAILED",
                "Document indexing failed."
        );

        assertEquals(AiJobStatus.FAILED, result.getStatus());

        assertEquals(
                DocumentIndexStatus.FAILED,
                manifest.getStatus()
        );

        verify(documentIndexVersionRepository).findByAiJobIdForUpdate(
                job.getId()
        );

        verify(documentIndexVersionRepository).save(manifest);
    }



    @Test
    void shouldKeepRagManifestIndexingWhenFailureSchedulesRetry() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.DOCUMENT_INDEXING,
                token
        );

        DocumentIndexVersion manifest = createRagManifest(job);

        when(aiJobRepository.findByIdForUpdate(job.getId()))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job)).thenReturn(job);

        Instant retryAt = Instant.now().plusSeconds(30);

        AiJob result = aiJobService.failJobAndMaybeScheduleRetry(
                job.getId(),
                token,
                "TEMPORARY_RAG_FAILURE",
                "A retry is available.",
                retryAt
        );

        assertEquals(AiJobStatus.QUEUED, result.getStatus());

        assertEquals(
                DocumentIndexStatus.INDEXING,
                manifest.getStatus()
        );

        verify(documentIndexVersionRepository, never())
                .findByAiJobIdForUpdate(job.getId());

        verify(documentIndexVersionRepository, never()).save(
                any(DocumentIndexVersion.class)
        );
    }


    @Test
    void shouldScheduleCleanupWhenRagFailureHasNoRetry() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.DOCUMENT_INDEXING,
                token
        );

        DocumentIndexVersion manifest = createRagManifest(job);

        when(aiJobRepository.findByIdForUpdate(job.getId()))
                .thenReturn(Optional.of(job));

        when(documentIndexVersionRepository.findByAiJobIdForUpdate(
                job.getId()
        )).thenReturn(Optional.of(manifest));

        when(aiJobRepository.save(job)).thenReturn(job);

        AiJob result = aiJobService.failJobAndMaybeScheduleRetry(
                job.getId(),
                token,
                "PERMANENT_RAG_FAILURE",
                "No retry will be scheduled.",
                null
        );

        assertEquals(AiJobStatus.FAILED, result.getStatus());

        assertEquals(
                DocumentIndexStatus.FAILED,
                manifest.getStatus()
        );

        verify(documentIndexVersionRepository).save(manifest);
    }


    // ============================================================
    // 25. SCHEDULE A RETRY
    // ============================================================

    @Test
    void shouldScheduleRetryAfterFailure() {

        AiJob job = createFailedJob();

        Instant retryAt = Instant.now().plusSeconds(60);

        when(aiJobRepository.findById(job.getId()))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job))
                .thenReturn(job);


        AiJob result = aiJobService.scheduleRetry(
                job.getId(),
                retryAt
        );


        assertEquals(
                AiJobStatus.QUEUED,
                result.getStatus()
        );

        assertEquals(retryAt, result.getAvailableAt());

        assertEquals(0, result.getProgressPercent());

        // The first attempt remains recorded.
        assertEquals(1, result.getAttemptCount());
    }

    @Test
    void shouldDeferImageGenerationWhenGeneratorIsBusy() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.IMAGE_GENERATION,
                token
        );

        job.updateProgress(35, "Generating image");

        when(aiJobRepository.findByIdForUpdate(job.getId()))
                .thenReturn(Optional.of(job));

        when(aiJobRepository.save(job))
                .thenReturn(job);

        Instant availableAt = Instant.now().plusSeconds(10);

        AiJob result =
                aiJobService.deferImageGenerationForGeneratorBusy(
                        job.getId(),
                        token,
                        availableAt
                );

        assertEquals(AiJobStatus.QUEUED, result.getStatus());
        assertEquals(0, result.getAttemptCount());

        assertNull(result.getLeaseToken());
        assertNull(result.getLeaseExpiresAt());

        assertEquals(availableAt, result.getAvailableAt());
        assertEquals(0, result.getProgressPercent());

        assertEquals(
                "Waiting for Stable Diffusion capacity.",
                result.getStatusMessage()
        );

        verify(aiJobRepository).findByIdForUpdate(job.getId());
        verify(aiJobRepository).save(job);
    }


    @Test
    void shouldRejectGeneratorBusyDeferralForNonImageGenerationJob() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJobWithLease(
                AiJobType.DOCUMENT_INDEXING,
                token
        );

        when(aiJobRepository.findByIdForUpdate(job.getId()))
                .thenReturn(Optional.of(job));

        assertThrows(
                ObjectStateConflictException.class,
                () -> aiJobService.deferImageGenerationForGeneratorBusy(
                        job.getId(),
                        token,
                        Instant.now().plusSeconds(10)
                )
        );

        assertEquals(AiJobStatus.RUNNING, job.getStatus());
        assertEquals(1, job.getAttemptCount());
        assertEquals(token, job.getLeaseToken());

        verify(aiJobRepository, never()).save(any(AiJob.class));
    }

    @Test
    void shouldCreateIndexingManifestAlongsideDocumentIndexingJob() {

        String checksum = "a".repeat(64);

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(storedObject.getOriginalFilename())
                .thenReturn("report.pdf");

        when(storedObject.getSizeBytes())
                .thenReturn(1024L);

        when(storedObject.getChecksumSha256())
                .thenReturn(checksum);

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));

        when(aiJobRepository.save(
                ArgumentMatchers.any(AiJob.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));

        AiJob createdJob = aiJobService.createJob(
                ownerId,
                AiJobType.DOCUMENT_INDEXING,
                objectId,
                "{}"
        );

        ArgumentCaptor<DocumentIndexVersion> captor =
                ArgumentCaptor.forClass(DocumentIndexVersion.class);

        verify(documentIndexVersionRepository)
                .save(captor.capture());

        DocumentIndexVersion manifest = captor.getValue();

        assertNotNull(manifest.getId());

        assertEquals(ownerId, manifest.getOwnerId());
        assertEquals(objectId, manifest.getObjectId());

        assertEquals(
                createdJob.getId(),
                manifest.getAiJobId()
        );

        assertEquals(
                checksum,
                manifest.getDocumentChecksum()
        );

        assertEquals(
                DocumentSourceType.DOCUMENT,
                manifest.getSourceType()
        );

        assertEquals(
                DocumentIndexStatus.INDEXING,
                manifest.getStatus()
        );

        assertEquals(
                AiJobStatus.QUEUED,
                createdJob.getStatus()
        );
    }

    @Test
    void shouldRejectDocumentIndexingWhenRagIsNotConfigured() {

        when(ragClient.isConfigured()).thenReturn(false);

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.DOCUMENT_INDEXING,
                        objectId,
                        "{}"
                )
        );

        assertEquals(503, exception.getStatusCode().value());

        // Rejection must happen before object lookup or persistence.
        verifyNoInteractions(
                aiJobRepository,
                documentIndexVersionRepository,
                objectRepository
        );
    }
    @Test
    void shouldRejectDocumentIndexingWhenQdrantCleanupIsDisabled() {

        // RAG itself is configured, but cleanup is disabled.
        ReflectionTestUtils.setField(
                aiJobService,
                "ragCleanupEnabled",
                false
        );

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.DOCUMENT_INDEXING,
                        objectId,
                        "{}"
                )
        );

        assertEquals(503, exception.getStatusCode().value());

        verifyNoInteractions(
                aiJobRepository,
                documentIndexVersionRepository,
                objectRepository
        );
    }




    @Test
    void shouldAcceptSupportedDocumentFormatsForIndexing() {

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(storedObject.getSizeBytes()).thenReturn(1024L);
        when(storedObject.getChecksumSha256())
                .thenReturn("a".repeat(64));

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));

        when(aiJobRepository.save(
                ArgumentMatchers.any(AiJob.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));

        List<String> filenames = List.of(
                "report.pdf",
                "notes.txt",
                "documentation.md"
        );

        for (String filename : filenames) {

            when(storedObject.getOriginalFilename())
                    .thenReturn(filename);

            AiJob result = aiJobService.createJob(
                    ownerId,
                    AiJobType.DOCUMENT_INDEXING,
                    objectId,
                    "{}"
            );

            assertEquals(
                    AiJobType.DOCUMENT_INDEXING,
                    result.getJobType()
            );

            assertEquals(AiJobStatus.QUEUED, result.getStatus());
        }

        verify(aiJobRepository, times(3)).save(
                ArgumentMatchers.any(AiJob.class)
        );

        verify(documentIndexVersionRepository, times(3))
                .save(ArgumentMatchers.any(DocumentIndexVersion.class));
    }

    @Test
    void shouldRejectUnsupportedDocumentFormat() {

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(storedObject.getOriginalFilename())
                .thenReturn("image.png");

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.DOCUMENT_INDEXING,
                        objectId,
                        "{}"
                )
        );

        verifyNoInteractions(aiJobRepository);
    }


    @Test
    void shouldRejectEmptyDocument() {

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(storedObject.getOriginalFilename())
                .thenReturn("empty.pdf");

        when(storedObject.getSizeBytes())
                .thenReturn(0L);

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.DOCUMENT_INDEXING,
                        objectId,
                        "{}"
                )
        );

        verifyNoInteractions(aiJobRepository);
    }



    @Test
    void shouldAcceptDocumentExactlyAtMaximumRagIndexingSize() {

        long maximumBytes = 25L * 1024 * 1024;

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(storedObject.getOriginalFilename())
                .thenReturn("report.pdf");

        when(storedObject.getSizeBytes())
                .thenReturn(maximumBytes);

        when(storedObject.getChecksumSha256())
                .thenReturn("a".repeat(64));

        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));

        when(aiJobRepository.save(
                ArgumentMatchers.any(AiJob.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));

        AiJob result = aiJobService.createJob(
                ownerId,
                AiJobType.DOCUMENT_INDEXING,
                objectId,
                "{}"
        );

        assertEquals(AiJobType.DOCUMENT_INDEXING, result.getJobType());
        assertEquals(AiJobStatus.QUEUED, result.getStatus());

        verify(aiJobRepository).save(
                ArgumentMatchers.any(AiJob.class)
        );

        verify(documentIndexVersionRepository).save(
                ArgumentMatchers.any(DocumentIndexVersion.class)
        );
    }


    @Test
    void shouldRejectDocumentOneByteAboveMaximumRagIndexingSize() {

        long maximumBytes = 25L * 1024 * 1024;

        StoredObject storedObject = mock(StoredObject.class);

        when(storedObject.getStatus())
                .thenReturn(ObjectStatus.ACTIVE);

        when(storedObject.getOriginalFilename())
                .thenReturn("report.pdf");

        when(storedObject.getSizeBytes())
                .thenReturn(maximumBytes + 1);


        when(objectRepository.findForAiJobCreation(
                objectId,
                ownerId
        )).thenReturn(Optional.of(storedObject));

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.DOCUMENT_INDEXING,
                        objectId,
                        "{}"
                )
        );

        verifyNoInteractions(
                aiJobRepository,
                documentIndexVersionRepository
        );
    }


    @Test
    void shouldQueueAnalysisForAlreadyActiveDistributedImage() {

        StoredObject image = new StoredObject(
                "distributed-cat.png",
                "image/png",
                2048,
                ownerId,
                com.stranger.application.domain.StorageMode.DISTRIBUTED
        );

        image.markDistributedActive("a".repeat(64));

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(image));

        when(aiJobRepository.save(any(AiJob.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        aiJobService.queueImageAnalysisForActiveObject(
                ownerId,
                objectId
        );

        ArgumentCaptor<AiJob> jobCaptor =
                ArgumentCaptor.forClass(AiJob.class);

        verify(aiJobRepository).save(jobCaptor.capture());

        AiJob job = jobCaptor.getValue();

        assertEquals(AiJobType.IMAGE_ANALYSIS, job.getJobType());
        assertEquals(AiJobStatus.QUEUED, job.getStatus());
        assertEquals(ownerId, job.getOwnerId());
        assertEquals(objectId, job.getInputObjectId());

        assertEquals(ObjectStatus.ACTIVE, image.getStatus());

        verify(objectRepository, times(2))
                .findForAiJobCreation(objectId, ownerId);
    }


    @Test
    void shouldNotQueueAnalysisForActiveNonImageObject() {

        StoredObject document = new StoredObject(
                "notes.txt",
                "text/plain",
                1024,
                ownerId,
                com.stranger.application.domain.StorageMode.DISTRIBUTED
        );

        document.markDistributedActive("b".repeat(64));

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(document));

        aiJobService.queueImageAnalysisForActiveObject(
                ownerId,
                objectId
        );

        verify(aiJobRepository, never()).save(any(AiJob.class));

        verify(objectRepository, times(1))
                .findForAiJobCreation(objectId, ownerId);
    }

    // ============================================================
    @Test
    void shouldNotQueueAnalysisForSvgObject() {

        StoredObject image = new StoredObject(
                "vector.svg",
                "image/svg+xml",
                2048,
                ownerId,
                com.stranger.application.domain.StorageMode.DISTRIBUTED
        );

        image.markDistributedActive("c".repeat(64));

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(image));

        aiJobService.queueImageAnalysisForActiveObject(
                ownerId,
                objectId
        );

        verify(aiJobRepository, never()).save(any(AiJob.class));
    }


    @Test
    void shouldNotQueueAnalysisForHeicObject() {

        StoredObject image = new StoredObject(
                "photo.heic",
                "image/heic",
                2048,
                ownerId,
                com.stranger.application.domain.StorageMode.DISTRIBUTED
        );

        image.markDistributedActive("d".repeat(64));

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(image));

        aiJobService.queueImageAnalysisForActiveObject(
                ownerId,
                objectId
        );

        verify(aiJobRepository, never()).save(any(AiJob.class));
    }


    @Test
    void shouldQueueAnalysisForAvifObject() {

        StoredObject image = new StoredObject(
                "photo.avif",
                "image/avif",
                2048,
                ownerId,
                com.stranger.application.domain.StorageMode.DISTRIBUTED
        );

        image.markDistributedActive("e".repeat(64));

        when(objectRepository.findForAiJobCreation(objectId, ownerId))
                .thenReturn(Optional.of(image));

        when(aiJobRepository.save(any(AiJob.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        aiJobService.queueImageAnalysisForActiveObject(
                ownerId,
                objectId
        );

        ArgumentCaptor<AiJob> jobCaptor =
                ArgumentCaptor.forClass(AiJob.class);

        verify(aiJobRepository).save(jobCaptor.capture());

        assertEquals(
                AiJobType.IMAGE_ANALYSIS,
                jobCaptor.getValue().getJobType()
        );

        assertEquals(
                objectId,
                jobCaptor.getValue().getInputObjectId()
        );
    }

    // TEST HELPERS
    // ============================================================

    /**
     * Creates a new queued AI job for testing.
     */
    private AiJob createQueuedJob() {

        return new AiJob(
                ownerId,
                AiJobType.RAG_QUESTION,
                objectId,
                "{}",
                3
        );
    }


    /**
     * Creates a running AI job.
     */
    private AiJob createRunningJob() {

        return createRunningJob(AiJobType.RAG_QUESTION);
    }


    /**
     * Creates a running job of the specified type.
     */
    private AiJob createRunningJob(AiJobType jobType) {

        AiJob job = new AiJob(
                ownerId,
                jobType,
                objectId,
                "{}",
                3
        );

        job.markRunning();

        return job;
    }


    /**
     * Creates a completed AI job.
     */
    private AiJob createCompletedJob() {

        AiJob job = createRunningJob();

        job.complete(
                null,
                "Test result"
        );

        return job;
    }


    /**
     * Creates a failed AI job.
     */
    private AiJob createFailedJob() {

        AiJob job = createRunningJob();

        job.fail(
                "TEST_FAILURE",
                "Simulated processing failure."
        );

        return job;
    }

    private AiJob createRunningJobWithLease(
            AiJobType jobType,
            UUID token
    ) {

        AiJob job = new AiJob(
                ownerId,
                jobType,
                objectId,
                "{}",
                3
        );

        job.markRunning(
                token,
                Instant.now().plusSeconds(300)
        );

        return job;
    }


    private DocumentIndexVersion createRagManifest(AiJob job) {

        return new DocumentIndexVersion(
                ownerId,
                objectId,
                job.getId(),
                "a".repeat(64),
                DocumentSourceType.DOCUMENT
        );
    }


    @Test
    void shouldRejectPublicCreationOfInternalPipelineJobs() {

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.IMAGE_ANALYSIS,
                        objectId,
                        "{}"
                )
        );

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.createJob(
                        ownerId,
                        AiJobType.IMAGE_INDEXING,
                        objectId,
                        "{}"
                )
        );

        verifyNoInteractions(
                aiJobRepository,
                objectRepository
        );
    }


    // ============================================================
    // ACTIVE IMAGE METADATA FOR INTERNAL INDEXING
    // ============================================================

    @Test
    void shouldRetrieveActiveImageMetadataForIndexing() {

        StoredObject image = mock(StoredObject.class);

        when(image.getContentType()).thenReturn("image/png");
        when(image.getOriginalFilename()).thenReturn("cat.png");
        when(image.getSizeBytes()).thenReturn(2048L);
        when(image.getChecksumSha256()).thenReturn("a".repeat(64));

        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(image));

        StoredObject result = aiJobService.getActiveImageForIndexing(
                ownerId,
                objectId
        );

        assertSame(image, result);

        verify(objectRepository).findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        );
    }

    @Test
    void shouldRejectMissingActiveImageForIndexing() {

        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.empty());

        assertThrows(
                ObjectNotFoundException.class,
                () -> aiJobService.getActiveImageForIndexing(
                        ownerId,
                        objectId
                )
        );
    }

    @Test
    void shouldRejectNonImageObjectForImageIndexing() {

        StoredObject document = mock(StoredObject.class);

        when(document.getContentType()).thenReturn("text/plain");

        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(document));

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.getActiveImageForIndexing(
                        ownerId,
                        objectId
                )
        );
    }

    @Test
    void shouldRejectImageWithInvalidChecksumForIndexing() {

        StoredObject image = mock(StoredObject.class);

        when(image.getContentType()).thenReturn("image/png");
        when(image.getOriginalFilename()).thenReturn("cat.png");
        when(image.getSizeBytes()).thenReturn(2048L);
        when(image.getChecksumSha256()).thenReturn("invalid");

        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(image));

        assertThrows(
                InvalidRequestException.class,
                () -> aiJobService.getActiveImageForIndexing(
                        ownerId,
                        objectId
                )
        );
    }

}