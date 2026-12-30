package com.stranger.application.ai.worker;
import java.util.concurrent.atomic.AtomicBoolean;

import com.stranger.application.ai.client.VlmClient;
import com.stranger.application.ai.client.VlmClientException;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.dto.response.VlmInferenceResponse;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.domain.StoredObject;

import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;

import com.stranger.application.storage.RequestCompletionCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.core.io.ByteArrayResource;

import org.springframework.core.io.Resource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

import java.time.Instant;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


/**
 * Tests the background worker responsible for VLM image analysis.
 *
 * These are unit tests.
 *
 * The actual FastAPI service and PaliGemma model are mocked.
 *
 * Tests cover:
 *
 * 1. No queued jobs.
 * 2. Successful image analysis.
 * 3. Invalid stored image.
 * 4. Temporary VLM service failure and retry.
 * 5. Cancellation during inference.
 *
 * The worker uses the real heartbeat service with a mocked AiJobService.
 * This allows the tests to verify the worker's resource lifecycle
 * without starting the actual VLM model.
 */
@ExtendWith(MockitoExtension.class)
class VlmImageAnalysisWorkerTest {

    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final UUID OBJECT_ID = UUID.randomUUID();

    private static final byte[] IMAGE_BYTES = {
            (byte) 0xFF,
            (byte) 0xD8,
            (byte) 0xFF,
            (byte) 0xE0,
            0x00,
            0x10
    };

    private static final String IMAGE_FILENAME = "cat.jpg";

    private static final String IMAGE_CONTENT_TYPE = "image/jpeg";

    private static final String PROMPT = "Describe this image.";

    @Mock
    private AiJobService aiJobService;

    @Mock
    private ObjectService objectService;

    @Mock
    private VlmClient vlmClient;

    @Mock
    private StoredObject storedObject;

    private ObjectMapper objectMapper;

    private AiJobLeaseHeartbeatService heartbeatService;

    private VlmImageAnalysisWorker worker;


    // ============================================================
    // TEST INITIALIZATION
    // ============================================================

    @BeforeEach
    void setUp() {

        // Use Jackson's standard JSON mapper.
        objectMapper = JsonMapper.builder().build();

        /*
         * Construct the real heartbeat service.
         *
         * Its AiJobService dependency is mocked, so no real database
         * operations are performed by these worker unit tests.
         */
        heartbeatService = new AiJobLeaseHeartbeatService(
                aiJobService
        );

        // Construct the worker using all its dependencies.
        worker = new VlmImageAnalysisWorker(
                aiJobService,
                objectService,
                vlmClient,
                objectMapper,
                heartbeatService
        );
    }


    /**
     * Shut down the heartbeat scheduler after each test.
     *
     * The worker normally closes individual leases automatically
     * through try-with-resources. This also shuts down the scheduler
     * itself so test threads cannot leak between tests.
     */
    @AfterEach
    void tearDown() {

        heartbeatService.shutdown();
    }


    // ============================================================
    // TEST 1: NO QUEUED JOBS
    // ============================================================

    @Test
    void processNextJob_shouldDoNothingWhenQueueIsEmpty() {

        // Arrange.
        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        )).thenReturn(Optional.empty());

        // Act.
        worker.processNextJob();

        // Assert.
        verify(aiJobService).claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        );

        // No image retrieval or inference should occur.
        verifyNoInteractions(objectService);
        verifyNoInteractions(vlmClient);

        // No completion operation should occur.
        verify(aiJobService, never()).completeImageAnalysisAndQueueIndexing(
                any(UUID.class),
                any(),
                anyString()
        );

        // No failure or retry operation should occur.
        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                anyString(),
                any()
        );
    }


    // ============================================================
    // TEST 2: SUCCESSFUL IMAGE ANALYSIS
    // ============================================================

    @Test
    void processNextJob_shouldCompleteImageAnalysisSuccessfully()
            throws Exception {

        // --------------------------------------------------------
        // ARRANGE
        // --------------------------------------------------------

        /*
         * Create a job with:
         *
         * - RUNNING status.
         * - A valid lease token.
         * - A future lease expiration timestamp.
         */
        AiJob job = createRunningJob(
                "{\"question\":\"Describe this image.\"}"
        );

        UUID jobId = job.getId();

        UUID leaseToken = job.getLeaseToken();

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJobForWorker(jobId, OWNER_ID))
                .thenReturn(job);

        // Return the image from StoreApp object storage.
        ObjectDownload download = new ObjectDownload(
                storedObject,
                new ByteArrayResource(IMAGE_BYTES)
        );

        when(objectService.download(
                OBJECT_ID,
                OWNER_ID
        )).thenReturn(download);

        when(storedObject.getOriginalFilename())
                .thenReturn(IMAGE_FILENAME);

        when(storedObject.getContentType())
                .thenReturn(IMAGE_CONTENT_TYPE);

        // Simulate a successful PaliGemma response.
        VlmInferenceResponse inferenceResponse =
                new VlmInferenceResponse(
                        "A cat sitting on a chair.",
                        41.638
                );

        when(vlmClient.analyzeImage(
                any(byte[].class),
                eq(IMAGE_FILENAME),
                eq(IMAGE_CONTENT_TYPE),
                eq(PROMPT),
                eq(100),
                eq(0.8),
                eq(0.9),
                eq(false)
        )).thenReturn(inferenceResponse);


        // --------------------------------------------------------
        // ACT
        // --------------------------------------------------------

        worker.processNextJob();


        // --------------------------------------------------------
        // ASSERT
        // --------------------------------------------------------

        // Assert: the correct job type was claimed.
        verify(aiJobService).claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        );

        // Assert: StoreApp retrieved the correct user's image.
        verify(objectService).download(
                OBJECT_ID,
                OWNER_ID
        );

        // Assert: progress updates include the ownership token.
        verify(aiJobService).updateProgress(
                jobId,
                leaseToken,
                5,
                "Preparing image analysis."
        );

        verify(aiJobService).updateProgress(
                jobId,
                leaseToken,
                20,
                "Retrieved input image."
        );

        verify(aiJobService).updateProgress(
                jobId,
                leaseToken,
                35,
                "Image prepared. Sending request to PaliGemma."
        );

        // Assert: image inference was executed.
        verify(vlmClient).analyzeImage(
                any(byte[].class),
                eq(IMAGE_FILENAME),
                eq(IMAGE_CONTENT_TYPE),
                eq(PROMPT),
                eq(100),
                eq(0.8),
                eq(0.9),
                eq(false)
        );

        /*
         * Assert: the description was persisted internally and image
         * indexing was queued atomically.
         *
         * IMAGE_ANALYSIS produces text, not a new stored object.
         */
        verify(aiJobService).completeImageAnalysisAndQueueIndexing(
                jobId,
                leaseToken,
                "A cat sitting on a chair."
        );

        // Successful execution must not schedule a retry.
        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                anyString(),
                any()
        );
    }


    // ============================================================
    // TEST 3: EMPTY STORED IMAGE
    // ============================================================

    @Test
    void processNextJob_shouldFailWhenStoredImageIsEmpty()
            throws IOException {

        // --------------------------------------------------------
        // ARRANGE
        // --------------------------------------------------------

        AiJob job = createRunningJob("{}");

        UUID jobId = job.getId();

        UUID leaseToken = job.getLeaseToken();

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJobForWorker(jobId, OWNER_ID))
                .thenReturn(job);

        // Return an empty stored image.
        ObjectDownload download = new ObjectDownload(
                storedObject,
                new ByteArrayResource(new byte[0])
        );

        when(objectService.download(
                OBJECT_ID,
                OWNER_ID
        )).thenReturn(download);


        // --------------------------------------------------------
        // ACT
        // --------------------------------------------------------

        worker.processNextJob();


        // --------------------------------------------------------
        // ASSERT
        // --------------------------------------------------------

        // Inference must not be called for an empty image.
        verifyNoInteractions(vlmClient);

        // Invalid input must be permanently failed.
        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(jobId),
                eq(leaseToken),
                eq("INVALID_IMAGE_ANALYSIS_REQUEST"),
                eq("The image-analysis request contains invalid input."),
                isNull()
        );

        // Invalid image data must not be retried.
        verify(aiJobService, never()).scheduleRetry(
                any(UUID.class),
                any(Instant.class)
        );

        // The job must not be completed.
        verify(aiJobService, never()).completeImageAnalysisAndQueueIndexing(
                any(UUID.class),
                any(UUID.class),
                                anyString()
        );
    }


    // ============================================================
    // TEST 4: TEMPORARY FASTAPI FAILURE
    // ============================================================

    @Test
    void processNextJob_shouldScheduleRetryWhenVlmServiceFails()
            throws IOException {

        // --------------------------------------------------------
        // ARRANGE
        // --------------------------------------------------------

        AiJob job = createRunningJob("{}");

        UUID jobId = job.getId();

        UUID leaseToken = job.getLeaseToken();

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJobForWorker(jobId, OWNER_ID))
                .thenReturn(job);

        ObjectDownload download = new ObjectDownload(
                storedObject,
                new ByteArrayResource(IMAGE_BYTES)
        );

        when(objectService.download(
                OBJECT_ID,
                OWNER_ID
        )).thenReturn(download);

        when(storedObject.getOriginalFilename())
                .thenReturn(IMAGE_FILENAME);

        when(storedObject.getContentType())
                .thenReturn(IMAGE_CONTENT_TYPE);

        // Simulate FastAPI being temporarily unavailable.
        when(vlmClient.analyzeImage(
                any(byte[].class),
                anyString(),
                anyString(),
                anyString(),
                anyInt(),
                anyDouble(),
                anyDouble(),
                anyBoolean()
        )).thenThrow(
                new VlmClientException(
                        "Unable to communicate with the VLM service."
                )
        );


        // --------------------------------------------------------
        // ACT
        // --------------------------------------------------------

        worker.processNextJob();


        // --------------------------------------------------------
        // ASSERT
        // --------------------------------------------------------

        /*
         * The failure and retry are now performed together
         * through one transactional service operation.
         */
        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(jobId),
                eq(leaseToken),
                eq("VLM_PROCESSING_FAILED"),
                eq("The image-analysis request could not be completed."),
                argThat(retryAt ->
                        retryAt != null
                                && retryAt.isAfter(Instant.now())
                                && retryAt.isBefore(
                                Instant.now().plusSeconds(10)
                        )
                )
        );

        // The original answer must not be persisted.
        verify(aiJobService, never()).completeImageAnalysisAndQueueIndexing(
                any(UUID.class),
                any(UUID.class),
                                anyString()
        );

        // The old separate retry operation must not be used.
        verify(aiJobService, never()).scheduleRetry(
                any(UUID.class),
                any(Instant.class)
        );
    }


    @Test
    void processNextJob_shouldCleanupDownloadedResourceWhenCancelledAfterDownload() throws IOException {

        AiJob job = createRunningJob("{}");

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        AiJob cancellingJob = mock(AiJob.class);

        when(cancellingJob.getStatus())
                .thenReturn(AiJobStatus.CANCELLING);

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        )).thenReturn(Optional.of(job));

        // First status check: RUNNING.
        // Second status check: CANCELLING, immediately after download.
        AtomicBoolean downloadCompleted = new AtomicBoolean(false);

when(aiJobService.getJobForWorker(jobId, OWNER_ID))
        .thenAnswer(invocation ->
                downloadCompleted.get() ? cancellingJob : job
        );

        Resource resource = mock(
                Resource.class,
                withSettings().extraInterfaces(RequestCompletionCleanup.class)
        );

        RequestCompletionCleanup cleanup =
                (RequestCompletionCleanup) resource;

        when(objectService.download(OBJECT_ID, OWNER_ID))
        .thenAnswer(invocation -> {
            downloadCompleted.set(true);
            return new ObjectDownload(storedObject, resource);
        });

        worker.processNextJob();

        // Cleanup must happen despite the early return.
        verify(objectService).download(OBJECT_ID, OWNER_ID);
        verify(cleanup).cleanup();

        // The stream was never opened.
        verify(resource, never()).getInputStream();

        // Inference must not run after cancellation.
        verifyNoInteractions(vlmClient);

        verify(aiJobService).acknowledgeCancellation(
                jobId,
                leaseToken
        );

        verify(aiJobService, never())
                .completeImageAnalysisAndQueueIndexing(
                        any(UUID.class),
                        any(UUID.class),
                        anyString()
                );
    }


    // ============================================================
    // TEST 5: CANCELLATION DURING INFERENCE
    // ============================================================

    @Test
    void processNextJob_shouldNotCompleteJobCancelledDuringInference()
            throws IOException {

        // --------------------------------------------------------
        // ARRANGE
        // --------------------------------------------------------

        AiJob job = createRunningJob(
                "{\"question\":\"Describe this image.\"}"
        );

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJobForWorker(jobId, OWNER_ID))
                .thenReturn(job);

        /*
         * Simulate the real service acknowledging cancellation.
         *
         * AiJobService is mocked in this unit test, so we explicitly
         * execute the entity's acknowledgement method.
         */
        when(aiJobService.acknowledgeCancellation(
                eq(jobId),
                eq(leaseToken)
        )).thenAnswer(invocation -> {

            UUID suppliedToken = invocation.getArgument(1);

            boolean acknowledged = job.acknowledgeCancellation(
                    suppliedToken,
                    Instant.now()
            );

            assertTrue(
                    acknowledged,
                    "The worker should acknowledge cancellation using its valid lease."
            );

            return job;
        });

        ObjectDownload download = new ObjectDownload(
                storedObject,
                new ByteArrayResource(IMAGE_BYTES)
        );

        when(objectService.download(
                OBJECT_ID,
                OWNER_ID
        )).thenReturn(download);

        when(storedObject.getOriginalFilename())
                .thenReturn(IMAGE_FILENAME);

        when(storedObject.getContentType())
                .thenReturn(IMAGE_CONTENT_TYPE);

        /*
         * Simulate the user cancelling the job while
         * PaliGemma is processing the image.
         *
         * The model finishes, but the job has been cancelled.
         */
        when(vlmClient.analyzeImage(
                any(byte[].class),
                anyString(),
                anyString(),
                anyString(),
                anyInt(),
                anyDouble(),
                anyDouble(),
                anyBoolean()
        )).thenAnswer(invocation -> {

            // Request cancellation while inference is running.
            // The worker must acknowledge it after inference returns.
            job.cancel();

            return new VlmInferenceResponse(
                    "A cat.",
                    41.0
            );
        });

        // --------------------------------------------------------
        // ACT
        // --------------------------------------------------------

        worker.processNextJob();


        // --------------------------------------------------------
        // ASSERT
        // --------------------------------------------------------

        assertEquals(
                AiJobStatus.CANCELLED,
                job.getStatus()
        );

        verify(aiJobService).acknowledgeCancellation(
                jobId,
                leaseToken
        );

        // The cancelled job must not be completed.
        verify(aiJobService, never()).completeImageAnalysisAndQueueIndexing(
                any(UUID.class),
                any(UUID.class),
                                anyString()
        );

        // Cancellation must not be converted into failure.
        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                anyString(),
                any()
        );

        // Cancellation must not schedule a retry.
        verify(aiJobService, never()).scheduleRetry(
                any(UUID.class),
                any(Instant.class)
        );
    }


    // ============================================================
    // TEST HELPER: CREATE A RUNNING JOB WITH A VALID LEASE
    // ============================================================

    /**
     * Creates an AI job already claimed by a worker.
     *
     * A real worker obtains this state through:
     *
     * AiJobService.claimNextQueuedJob()
     *
     * The helper simulates that transition by generating a
     * unique ownership token and a future expiration timestamp.
     *
     * @param requestPayload AI job request parameters
     * @return running job with a valid lease
     */
    private AiJob createRunningJob(String requestPayload) {

        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_ANALYSIS,
                OBJECT_ID,
                requestPayload,
                3
        );

        // Generate a unique token representing this worker's ownership.
        UUID leaseToken = UUID.randomUUID();

        // Give the test job a lease lasting 120 seconds.
        Instant leaseExpiresAt = Instant.now().plusSeconds(120);

        // Simulate the actual database claiming operation.
        job.markRunning(
                leaseToken,
                leaseExpiresAt
        );

        return job;
    }

    // ============================================================
// TEST 6: REJECT COMPLETION AFTER LEASE OWNERSHIP IS LOST
// ============================================================

    @Test
    void processNextJob_shouldNotModifyJobWhenLeaseOwnershipIsRejected()
            throws IOException {

        // Arrange: create a job with a valid initial lease.
        AiJob job = createRunningJob(
                "{\"question\":\"Describe this image.\"}"
        );

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_ANALYSIS
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJobForWorker(jobId, OWNER_ID))
                .thenReturn(job);

        ObjectDownload download = new ObjectDownload(
                storedObject,
                new ByteArrayResource(IMAGE_BYTES)
        );

        when(objectService.download(
                OBJECT_ID,
                OWNER_ID
        )).thenReturn(download);

        when(storedObject.getOriginalFilename())
                .thenReturn(IMAGE_FILENAME);

        when(storedObject.getContentType())
                .thenReturn(IMAGE_CONTENT_TYPE);

        VlmInferenceResponse response =
                new VlmInferenceResponse(
                        "A cat sitting on a chair.",
                        41.638
                );

        when(vlmClient.analyzeImage(
                any(byte[].class),
                anyString(),
                anyString(),
                anyString(),
                anyInt(),
                anyDouble(),
                anyDouble(),
                anyBoolean()
        )).thenReturn(response);

        /*
         * Simulate PostgreSQL rejecting the completion request.
         *
         * This represents a worker whose lease token is no longer valid.
         */
        when(aiJobService.completeImageAnalysisAndQueueIndexing(
                jobId,
                leaseToken,
                response.answer()
        )).thenThrow(
                new com.stranger.application.ai.service.AiJobLeaseLostException(
                        "Worker no longer owns this AI job."
                )
        );

        // Act.
        worker.processNextJob();

        // Assert: inference was performed.
        verify(vlmClient).analyzeImage(
                any(byte[].class),
                anyString(),
                anyString(),
                anyString(),
                anyInt(),
                anyDouble(),
                anyDouble(),
                anyBoolean()
        );

        // The completion attempt used the original lease token.
        verify(aiJobService).completeImageAnalysisAndQueueIndexing(
                jobId,
                leaseToken,
                response.answer()
        );

        /*
         * Once ownership is rejected, the worker must not
         * attempt failure handling or retry scheduling.
         */
        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                anyString(),
                any()
        );

        verify(aiJobService, never()).scheduleRetry(
                any(UUID.class),
                any(Instant.class)
        );
    }
}