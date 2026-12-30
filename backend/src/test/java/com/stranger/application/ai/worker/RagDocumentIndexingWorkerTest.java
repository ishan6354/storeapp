package com.stranger.application.ai.worker;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagIndexingResponse;

import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.domain.QdrantCleanupStatus;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.ai.rag.service.DocumentIndexPublicationService;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobLeaseLostException;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.domain.StoredObject;

import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.core.io.ByteArrayResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.time.Instant;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


/**
 * Unit tests for the RAG document-indexing worker.
 *
 * The Python service, database repositories and publication service
 * are mocked. The real AI job heartbeat service is used.
 */
@ExtendWith(MockitoExtension.class)
class RagDocumentIndexingWorkerTest {

    private static final UUID OWNER_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final String FILENAME = "notes.txt";

    private static final String CHECKSUM = "a".repeat(64);

    private static final byte[] DOCUMENT_BYTES =
            "StoreApp RAG indexing integration test document."
                    .getBytes(StandardCharsets.UTF_8);

    @Mock
    private AiJobService aiJobService;

    @Mock
    private ObjectService objectService;

    @Mock
    private RagClient ragClient;

    @Mock
    private DocumentIndexVersionRepository indexVersionRepository;

    @Mock
    private DocumentIndexPublicationService publicationService;

    private AiJobLeaseHeartbeatService heartbeatService;

    private RagDocumentIndexingWorker worker;

    private StoredObject storedObject;

    private AiJob job;

    private DocumentIndexVersion manifest;


    @BeforeEach
    void setUp() {

        heartbeatService = new AiJobLeaseHeartbeatService(
                aiJobService
        );

        // Existing indexing tests run with RAG configured.
        lenient().when(ragClient.isConfigured()).thenReturn(true);

        worker = new RagDocumentIndexingWorker(
                aiJobService,
                objectService,
                ragClient,
                indexVersionRepository,
                publicationService,
                heartbeatService
        );
    }


    @AfterEach
    void tearDown() {
        heartbeatService.shutdown();
    }


    // ============================================================
    // TEST HELPERS
    // ============================================================

    private void arrangeValidJob() throws Exception {

        storedObject = new StoredObject(
                FILENAME,
                "text/plain",
                DOCUMENT_BYTES.length,
                OWNER_ID
        );

        storedObject.markActive(CHECKSUM);

        job = new AiJob(
                OWNER_ID,
                AiJobType.DOCUMENT_INDEXING,
                storedObject.getId(),
                "{}",
                3
        );

        UUID leaseToken = UUID.randomUUID();

        job.markRunning(
                leaseToken,
                Instant.now().plusSeconds(120)
        );

        manifest = new DocumentIndexVersion(
                OWNER_ID,
                storedObject.getId(),
                job.getId(),
                CHECKSUM,
                DocumentSourceType.DOCUMENT
        );

        when(aiJobService.claimNextQueuedJob(
                AiJobType.DOCUMENT_INDEXING
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJob(
                job.getId(),
                OWNER_ID
        )).thenReturn(job);

        when(indexVersionRepository.findByAiJobId(
                job.getId()
        )).thenReturn(Optional.of(manifest));

    }


    private void arrangeDocumentDownload() throws java.io.IOException {

        when(objectService.download(
                storedObject.getId(),
                OWNER_ID
        )).thenReturn(
                new ObjectDownload(
                        storedObject,
                        new ByteArrayResource(DOCUMENT_BYTES)
                )
        );
    }


    private RagIndexingResponse successfulResponse() {

        return new RagIndexingResponse(
                OWNER_ID,
                storedObject.getId(),
                job.getId(),
                manifest.getId(),
                job.getAttemptCount(),
                FILENAME,
                CHECKSUM,
                4,
                DOCUMENT_BYTES.length,
                "document",
                "COMPLETED"
        );
    }


    private void mockSuccessfulIndexing(
            AtomicReference<Path> uploadedPath
    ) {

        when(ragClient.indexDocument(
                any(Path.class),
                eq(FILENAME),
                eq(OWNER_ID),
                eq(storedObject.getId()),
                eq(job.getId()),
                eq(manifest.getId()),
                eq(job.getAttemptCount()),
                eq(CHECKSUM),
                eq((long) DOCUMENT_BYTES.length)
        )).thenAnswer(invocation -> {

            Path temporaryFile = invocation.getArgument(0);

            uploadedPath.set(temporaryFile);

            assertTrue(
                    Files.exists(temporaryFile),
                    "Temporary document must exist during upload."
            );

            try {
                assertArrayEquals(
                        DOCUMENT_BYTES,
                        Files.readAllBytes(temporaryFile),
                        "Uploaded document contents must match the original."
                );
            } catch (java.io.IOException exception) {
                throw new AssertionError(
                        "Could not read the temporary document.",
                        exception
                );
            }

            return successfulResponse();
        });
    }


    // ============================================================
    // TEST 1: EMPTY QUEUE
    // ============================================================

    @Test
    void shouldDoNothingWhenQueueIsEmpty() {

        when(aiJobService.claimNextQueuedJob(
                AiJobType.DOCUMENT_INDEXING
        )).thenReturn(Optional.empty());

        worker.processNextJob();

        verify(aiJobService).claimNextQueuedJob(
                AiJobType.DOCUMENT_INDEXING
        );

        verifyNoInteractions(
                objectService,
                indexVersionRepository,
                publicationService
        );

        verify(ragClient).isConfigured();
        verifyNoMoreInteractions(ragClient);
    }


    // ============================================================
    // TEST 2: SUCCESSFUL DOCUMENT INDEXING
    // ============================================================

    @Test
    void shouldIndexAndPublishDocumentSuccessfully()
            throws Exception {

        arrangeValidJob();
        arrangeDocumentDownload();

        UUID leaseToken = job.getLeaseToken();

        AtomicReference<Path> uploadedPath =
                new AtomicReference<>();

        mockSuccessfulIndexing(uploadedPath);

        when(publicationService.publish(
                manifest.getId(),
                leaseToken,
                job.getAttemptCount(),
                4
        )).thenReturn(manifest);

        worker.processNextJob();

        assertNotNull(uploadedPath.get());

        assertFalse(
                Files.exists(uploadedPath.get()),
                "Temporary document must be deleted after processing."
        );

        verify(aiJobService).claimNextQueuedJob(
                AiJobType.DOCUMENT_INDEXING
        );

        verify(objectService).download(
                storedObject.getId(),
                OWNER_ID
        );

        verify(ragClient).indexDocument(
                any(Path.class),
                eq(FILENAME),
                eq(OWNER_ID),
                eq(storedObject.getId()),
                eq(job.getId()),
                eq(manifest.getId()),
                eq(1),
                eq(CHECKSUM),
                eq((long) DOCUMENT_BYTES.length)
        );

        verify(publicationService).publish(
                manifest.getId(),
                leaseToken,
                1,
                4
        );

        verify(aiJobService, never()).completeJob(
                any(UUID.class),
                any(UUID.class),
                any(),
                anyString()
        );

        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                anyString(),
                any()
        );
    }


    // ============================================================
    // TEST 3: MISSING MANIFEST
    // ============================================================

    @Test
    void shouldFailJobWhenManifestIsMissing()
            throws Exception {

        arrangeValidJob();

        when(indexVersionRepository.findByAiJobId(
                job.getId()
        )).thenReturn(Optional.empty());

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(job.getLeaseToken()),
                eq("INVALID_RAG_INDEXING_REQUEST"),
                eq("The document does not satisfy RAG indexing requirements."),
                isNull()
        );

        verifyNoInteractions(
            publicationService
        );
        verify(ragClient).isConfigured();
        verifyNoMoreInteractions(ragClient);

        verify(objectService, never()).download(
                any(UUID.class),
                any(UUID.class)
        );
    }



    // ============================================================
    // TEST: REJECT DOCUMENT ABOVE THE RAG SIZE LIMIT
    // ============================================================

    @Test
    void shouldRejectOversizedDocumentBeforeCallingPython()
            throws Exception {

        arrangeValidJob();

        // Keep the original object identity but simulate oversized metadata.
        StoredObject oversizedMetadata = spy(storedObject);

        doReturn(25L * 1024 * 1024 + 1)
                .when(oversizedMetadata)
                .getSizeBytes();

        when(objectService.download(
                storedObject.getId(),
                OWNER_ID
        )).thenReturn(
                new ObjectDownload(
                        oversizedMetadata,
                        new ByteArrayResource(DOCUMENT_BYTES)
                )
        );

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(job.getLeaseToken()),
                eq("INVALID_RAG_INDEXING_REQUEST"),
                eq("The document does not satisfy RAG indexing requirements."),
                isNull()
        );

        verify(objectService).download(
                storedObject.getId(),
                OWNER_ID
        );

        // Oversized documents must never reach Python or publication.
        verifyNoInteractions(
            publicationService
        );
        verify(ragClient).isConfigured();
        verifyNoMoreInteractions(ragClient);

        assertEquals(
                QdrantCleanupStatus.NOT_REQUIRED,
                manifest.getQdrantCleanupStatus()
        );
    }

    // ============================================================
    // TEST 4: RETRY AFTER PYTHON SERVICE FAILURE
    // ============================================================

    @Test
    void shouldScheduleRetryWhenPythonIndexingFails()
            throws Exception {

        arrangeValidJob();
        arrangeDocumentDownload();

        when(ragClient.indexDocument(
                any(Path.class),
                anyString(),
                any(UUID.class),
                any(UUID.class),
                any(UUID.class),
                any(UUID.class),
                anyInt(),
                anyString(),
                anyLong()
        )).thenThrow(
                new IllegalStateException(
                        "Python RAG service unavailable."
                )
        );

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(job.getLeaseToken()),
                eq("RAG_DOCUMENT_INDEXING_FAILED"),
                eq("The document could not be indexed."),
                argThat(retryAt ->
                        retryAt != null
                                && retryAt.isAfter(Instant.now())
                                && retryAt.isBefore(
                                        Instant.now().plusSeconds(10)
                                )
                )
        );

        verifyNoInteractions(publicationService);

        /*
         * Do not queue manifest cleanup when an indexing retry
         * is still possible.
         */
        assertEquals(
                QdrantCleanupStatus.NOT_REQUIRED,
                manifest.getQdrantCleanupStatus()
        );

        assertEquals(
                0,
                manifest.getChunkCount()
        );
    }


    // ============================================================
    // TEST 5: LEASE LOST DURING PUBLICATION
    // ============================================================

    @Test
    void shouldNotUpdateJobAfterPublicationRejectsLease()
            throws Exception {

        arrangeValidJob();
        arrangeDocumentDownload();

        UUID leaseToken = job.getLeaseToken();

        AtomicReference<Path> uploadedPath =
                new AtomicReference<>();

        mockSuccessfulIndexing(uploadedPath);

        when(publicationService.publish(
                manifest.getId(),
                leaseToken,
                1,
                4
        )).thenThrow(
                new AiJobLeaseLostException(
                        "Worker no longer owns the indexing lease."
                )
        );

        worker.processNextJob();

        verify(publicationService).publish(
                manifest.getId(),
                leaseToken,
                1,
                4
        );

        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                anyString(),
                any()
        );

        verify(aiJobService, never()).completeJob(
                any(UUID.class),
                any(UUID.class),
                any(),
                anyString()
        );

        assertNotNull(uploadedPath.get());

        assertFalse(
                Files.exists(uploadedPath.get()),
                "Temporary document must be cleaned after lease loss."
        );
    }


    // ============================================================
    // TEST 6: CANCELLATION AFTER PYTHON INDEXING
    // ============================================================

    @Test
    void shouldAcknowledgeCancellationAndNotPublishDocument()
            throws Exception {

        arrangeValidJob();
        arrangeDocumentDownload();

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        when(ragClient.indexDocument(
                any(Path.class),
                eq(FILENAME),
                eq(OWNER_ID),
                eq(storedObject.getId()),
                eq(jobId),
                eq(manifest.getId()),
                eq(1),
                eq(CHECKSUM),
                eq((long) DOCUMENT_BYTES.length)
        )).thenAnswer(invocation -> {

            // Simulate a cancellation request during indexing.
            job.cancel();

            return successfulResponse();
        });

        when(aiJobService.acknowledgeCancellation(
                eq(jobId),
                eq(leaseToken)
        )).thenAnswer(invocation -> {

            boolean acknowledged = job.acknowledgeCancellation(
                    leaseToken,
                    Instant.now()
            );

            assertTrue(
                    acknowledged,
                    "Cancellation should be acknowledged by the lease owner."
            );

            return job;
        });

        worker.processNextJob();

        assertEquals(
                AiJobStatus.CANCELLED,
                job.getStatus()
        );

        verify(aiJobService).acknowledgeCancellation(
                jobId,
                leaseToken
        );

        verifyNoInteractions(publicationService);

        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                anyString(),
                any()
        );

        /*
         * Cancellation does not prove that Python has stopped writing.
         * Therefore cleanup must not be scheduled here.
         */
        assertEquals(
                QdrantCleanupStatus.NOT_REQUIRED,
                manifest.getQdrantCleanupStatus()
        );
    }

    @Test
    void shouldNotClaimDocumentJobWhenRagIsNotConfigured() throws IOException {

        when(ragClient.isConfigured()).thenReturn(false);

        worker.processNextJob();

        verify(aiJobService, never()).claimNextQueuedJob(
                AiJobType.DOCUMENT_INDEXING
        );

        verify(objectService, never()).download(
                any(UUID.class),
                any(UUID.class)
        );

        verify(ragClient, never()).indexDocument(
                any(),
                anyString(),
                any(UUID.class),
                any(UUID.class),
                any(UUID.class),
                any(UUID.class),
                anyInt(),
                anyString(),
                anyLong()
        );
    }
}
