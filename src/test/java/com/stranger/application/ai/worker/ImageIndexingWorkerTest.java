package com.stranger.application.ai.worker;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagIndexingResponse;

import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.ai.rag.service.DocumentIndexPublicationService;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.domain.StoredObject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import java.time.Instant;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


/**
 * Unit tests for internal image indexing.
 *
 * The database repositories, Python RAG client and publication
 * service are mocked. The real lease heartbeat service is used.
 *
 * These tests also verify that the image worker sends the internal
 * description to RAG rather than downloading the original image.
 */
@ExtendWith(MockitoExtension.class)
class ImageIndexingWorkerTest {

    private static final UUID OWNER_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final String FILENAME = "cat.png";

    private static final String CHECKSUM = "a".repeat(64);

    private static final String OTHER_CHECKSUM = "b".repeat(64);

    private static final String DESCRIPTION =
            "A cat sitting beside a window.";

    @Mock
    private AiJobService aiJobService;

    @Mock
    private RagClient ragClient;

    @Mock
    private DocumentIndexVersionRepository indexVersionRepository;

    @Mock
    private DocumentIndexPublicationService publicationService;

    private AiJobLeaseHeartbeatService heartbeatService;

    private ImageIndexingWorker worker;

    private StoredObject storedImage;

    private AiJob job;

    private DocumentIndexVersion manifest;

    private UUID sourceAnalysisJobId;


    @BeforeEach
    void setUp() {

        heartbeatService = new AiJobLeaseHeartbeatService(
                aiJobService
        );

        // Existing indexing tests run with RAG configured.
        lenient().when(ragClient.isConfigured()).thenReturn(true);

        worker = new ImageIndexingWorker(
                aiJobService,
                ragClient,
                indexVersionRepository,
                publicationService,
                heartbeatService,
                JsonMapper.builder().build()
        );
    }


    @AfterEach
    void tearDown() {
        heartbeatService.shutdown();
    }


    // ============================================================
    // TEST HELPERS
    // ============================================================

    private void arrangeJob(
            String requestPayload,
            String storedChecksum,
            String manifestChecksum
    ) {

        storedImage = new StoredObject(
                FILENAME,
                "image/png",
                2048,
                OWNER_ID
        );

        storedImage.markActive(storedChecksum);

        sourceAnalysisJobId = UUID.randomUUID();

        job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_INDEXING,
                storedImage.getId(),
                requestPayload,
                3
        );

        UUID leaseToken = UUID.randomUUID();

        job.markRunning(
                leaseToken,
                Instant.now().plusSeconds(120)
        );

        manifest = new DocumentIndexVersion(
                OWNER_ID,
                storedImage.getId(),
                job.getId(),
                manifestChecksum,
                DocumentSourceType.IMAGE
        );

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_INDEXING
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJobForWorker(
                job.getId(),
                OWNER_ID
        )).thenReturn(job);
    }


    private void arrangeValidJob() {

        arrangeJob(
                "{\"sourceAnalysisJobId\":\"" + sourceAnalysisJobIdPlaceholder() + "\"}",
                CHECKSUM,
                CHECKSUM
        );
    }


    private String sourceAnalysisJobIdPlaceholder() {

        if (sourceAnalysisJobId == null) {
            sourceAnalysisJobId = UUID.randomUUID();
        }

        return sourceAnalysisJobId.toString();
    }


    private void arrangeValidMetadataAndDescription() {

        when(aiJobService.getActiveImageForIndexing(
                OWNER_ID,
                storedImage.getId()
        )).thenReturn(storedImage);

        when(aiJobService.getImageDescriptionForIndexing(
                OWNER_ID,
                storedImage.getId(),
                sourceAnalysisJobId
        )).thenReturn(DESCRIPTION);
    }


    private RagIndexingResponse successfulResponse() {

        long descriptionBytes =
                DESCRIPTION.getBytes(StandardCharsets.UTF_8).length;

        return new RagIndexingResponse(
                OWNER_ID,
                storedImage.getId(),
                job.getId(),
                manifest.getId(),
                job.getAttemptCount(),
                FILENAME,
                CHECKSUM,
                3,
                descriptionBytes,
                "image",
                "COMPLETED"
        );
    }


    private void arrangeManifest() {

        when(indexVersionRepository.findByAiJobId(
                job.getId()
        )).thenReturn(Optional.of(manifest));
    }


    // ============================================================
    // TEST 1: EMPTY QUEUE
    // ============================================================

    @Test
    void shouldDoNothingWhenImageIndexingQueueIsEmpty() {

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_INDEXING
        )).thenReturn(Optional.empty());

        worker.processNextJob();

        verify(aiJobService).claimNextQueuedJob(
                AiJobType.IMAGE_INDEXING
        );

        verifyNoInteractions(
            indexVersionRepository,
            publicationService
        );
        verify(ragClient).isConfigured();
        verifyNoMoreInteractions(ragClient);
    }


    // ============================================================
    // TEST 2: SUCCESSFUL IMAGE INDEXING
    // ============================================================

    @Test
    void shouldIndexAndPublishImageDescriptionSuccessfully() {

        arrangeJob(
                "{\"sourceAnalysisJobId\":\"" + UUID.randomUUID() + "\"}",
                CHECKSUM,
                CHECKSUM
        );

        // Extract the same parent job ID used in the request.
        sourceAnalysisJobId = UUID.fromString(
                job.getRequestPayload()
                        .replace(
                                "{\"sourceAnalysisJobId\":\"",
                                ""
                        )
                        .replace("\"}", "")
        );

        arrangeManifest();
        arrangeValidMetadataAndDescription();

        when(ragClient.indexImageDescription(
                eq(DESCRIPTION),
                eq(FILENAME),
                eq(OWNER_ID),
                eq(storedImage.getId()),
                eq(job.getId()),
                eq(manifest.getId()),
                eq(job.getAttemptCount()),
                eq(CHECKSUM)
        )).thenReturn(successfulResponse());

        UUID leaseToken = job.getLeaseToken();

        when(publicationService.publish(
                manifest.getId(),
                leaseToken,
                job.getAttemptCount(),
                3
        )).thenReturn(manifest);

        worker.processNextJob();

        verify(ragClient).indexImageDescription(
                DESCRIPTION,
                FILENAME,
                OWNER_ID,
                storedImage.getId(),
                job.getId(),
                manifest.getId(),
                job.getAttemptCount(),
                CHECKSUM
        );

        verify(publicationService).publish(
                manifest.getId(),
                leaseToken,
                job.getAttemptCount(),
                3
        );

        verify(aiJobService).getActiveImageForIndexing(
                OWNER_ID,
                storedImage.getId()
        );

        verify(aiJobService).getImageDescriptionForIndexing(
                OWNER_ID,
                storedImage.getId(),
                sourceAnalysisJobId
        );

        verify(aiJobService, atLeastOnce()).getJobForWorker(
                job.getId(),
                OWNER_ID
        );

        verify(aiJobService, never()).getJob(
                job.getId(),
                OWNER_ID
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
    // TEST 3: INVALID PARENT VLM JOB REFERENCE
    // ============================================================

    @Test
    void shouldRejectInvalidParentAnalysisJobReference() {

        arrangeJob(
                "not-valid-json",
                CHECKSUM,
                CHECKSUM
        );

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(job.getLeaseToken()),
                eq("INVALID_IMAGE_INDEXING_REQUEST"),
                eq("The image does not satisfy image-indexing requirements."),
                isNull()
        );

        verifyNoInteractions(
            indexVersionRepository,
            publicationService
        );
        verify(ragClient).isConfigured();
        verifyNoMoreInteractions(ragClient);

        verify(aiJobService, never())
                .getImageDescriptionForIndexing(
                        any(UUID.class),
                        any(UUID.class),
                        any(UUID.class)
                );
    }


    // ============================================================
    // TEST 4: MISSING IMAGE MANIFEST
    // ============================================================

    @Test
    void shouldRejectMissingImageManifest() {

        arrangeJob(
                "{\"sourceAnalysisJobId\":\"" + UUID.randomUUID() + "\"}",
                CHECKSUM,
                CHECKSUM
        );

        when(indexVersionRepository.findByAiJobId(
                job.getId()
        )).thenReturn(Optional.empty());

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(job.getLeaseToken()),
                eq("INVALID_IMAGE_INDEXING_REQUEST"),
                eq("The image does not satisfy image-indexing requirements."),
                isNull()
        );

        verifyNoInteractions(
            publicationService
        );
        verify(ragClient).isConfigured();
        verifyNoMoreInteractions(ragClient);

        verify(aiJobService, never())
                .getActiveImageForIndexing(
                        any(UUID.class),
                        any(UUID.class)
                );
    }


    // ============================================================
    // TEST 5: IMAGE CHECKSUM DOES NOT MATCH MANIFEST
    // ============================================================

    @Test
    void shouldRejectImageWhenChecksumDoesNotMatchManifest() {

        arrangeJob(
                "{\"sourceAnalysisJobId\":\"" + UUID.randomUUID() + "\"}",
                CHECKSUM,
                OTHER_CHECKSUM
        );

        arrangeManifest();

        when(aiJobService.getActiveImageForIndexing(
                OWNER_ID,
                storedImage.getId()
        )).thenReturn(storedImage);

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(job.getLeaseToken()),
                eq("INVALID_IMAGE_INDEXING_REQUEST"),
                eq("The image does not satisfy image-indexing requirements."),
                isNull()
        );

        verifyNoInteractions(
            publicationService
        );
        verify(ragClient).isConfigured();
        verifyNoMoreInteractions(ragClient);

        verify(aiJobService, never())
                .getImageDescriptionForIndexing(
                        any(UUID.class),
                        any(UUID.class),
                        any(UUID.class)
                );
    }


    // ============================================================
    // TEST 6: INVALID PYTHON RESPONSE IS RETRYABLE
    // ============================================================

    @Test
    void shouldScheduleRetryWhenPythonReturnsUnexpectedSourceType() {

        arrangeJob(
                "{\"sourceAnalysisJobId\":\"" + UUID.randomUUID() + "\"}",
                CHECKSUM,
                CHECKSUM
        );

        arrangeManifest();
        arrangeValidMetadataAndDescription();

        RagIndexingResponse invalidResponse =
                new RagIndexingResponse(
                        OWNER_ID,
                        storedImage.getId(),
                        job.getId(),
                        manifest.getId(),
                        job.getAttemptCount(),
                        FILENAME,
                        CHECKSUM,
                        3,
                        DESCRIPTION.getBytes(StandardCharsets.UTF_8).length,
                        "document",
                        "COMPLETED"
                );

        when(ragClient.indexImageDescription(
                eq(DESCRIPTION),
                eq(FILENAME),
                eq(OWNER_ID),
                eq(storedImage.getId()),
                eq(job.getId()),
                eq(manifest.getId()),
                eq(job.getAttemptCount()),
                eq(CHECKSUM)
        )).thenReturn(invalidResponse);

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(job.getLeaseToken()),
                eq("IMAGE_INDEXING_FAILED"),
                eq("The image description could not be indexed."),
                any(Instant.class)
        );

        verify(publicationService, never()).publish(
                any(UUID.class),
                any(UUID.class),
                anyInt(),
                anyInt()
        );
    }

    @Test
    void shouldNotClaimImageJobWhenRagIsNotConfigured() {

        when(ragClient.isConfigured()).thenReturn(false);

        worker.processNextJob();

        verify(aiJobService, never()).claimNextQueuedJob(
                AiJobType.IMAGE_INDEXING
        );

        verify(indexVersionRepository, never())
                .findByAiJobId(any(UUID.class));

        verify(publicationService, never()).publish(
                any(UUID.class),
                any(UUID.class),
                anyInt(),
                anyInt()
        );
    }
}