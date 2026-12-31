package com.stranger.application.ai.worker;

import com.stranger.application.ai.client.StableDiffusionClient;
import com.stranger.application.ai.client.StableDiffusionClientException;
import com.stranger.application.ai.client.StableDiffusionGeneratorBusyException;
import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.service.AiImagePreviewCompletionService;
import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.storage.AiImagePreviewStorageService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;


@ExtendWith(MockitoExtension.class)
class StableDiffusionGenerationWorkerTest {

    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final String REQUEST_PAYLOAD = """
            {
                "prompt": "A landscape with mountains",
                "negative_prompt": "",
                "num_inference_steps": 20,
                "guidance_scale": 7.5,
                "classifier_free_guidance": true
            }
            """;

    @Mock
    private AiJobService aiJobService;

    @Mock
    private StableDiffusionClient stableDiffusionClient;

    @Mock
    private AiImagePreviewStorageService previewStorage;

    @Mock
    private AiImagePreviewCompletionService previewCompletionService;

    private ObjectMapper objectMapper;

    private AiJobLeaseHeartbeatService heartbeatService;

    private StableDiffusionGenerationWorker worker;


    @BeforeEach
    void setUp() {

        objectMapper = JsonMapper.builder().build();

        // Use the real heartbeat lifecycle with a mocked job service.
        heartbeatService = new AiJobLeaseHeartbeatService(
                aiJobService
        );

        worker = new StableDiffusionGenerationWorker(
                aiJobService,
                stableDiffusionClient,
                previewStorage,
                previewCompletionService,
                objectMapper,
                heartbeatService
        );
    }


    @AfterEach
    void tearDown() {

        heartbeatService.shutdown();
    }


    // ============================================================
    // TEST 1: READ TIMEOUT MUST NOT SCHEDULE ANOTHER GENERATION
    // ============================================================

    @Test
    void processNextJob_shouldNotRetryWhenGenerationRequestTimesOut() {

        // Arrange.
        AiJob job = createRunningJob();

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        arrangeClaimedJob(job);

        when(stableDiffusionClient.generate(
                anyString(),
                anyString(),
                anyInt(),
                anyDouble(),
                isNull(),
                anyBoolean()
        )).thenThrow(
                new StableDiffusionClientException(
                        "Stable Diffusion response timed out.",
                        false
                )
        );


        // Act.
        worker.processNextJob();


        // Assert: generation was attempted.
        verify(stableDiffusionClient).generate(
                eq("A landscape with mountains"),
                eq(""),
                eq(20),
                eq(7.5),
                isNull(),
                eq(true)
        );

        /*
         * A read timeout is ambiguous:
         * the Python service may still be generating the image.
         *
         * Therefore the current attempt must fail permanently
         * instead of queuing another generation request.
         */
        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(jobId),
                eq(leaseToken),
                eq("STABLE_DIFFUSION_REQUEST_FAILED"),
                eq("The image-generation request could not be completed."),
                isNull()
        );

        // The worker must not stage or publish a preview.
        verifyNoInteractions(
                previewStorage,
                previewCompletionService
        );
    }


    // ============================================================
    @Test
    void shouldDeferWhenGeneratorIsBusyWithoutConsumingAttempt() {

        AiJob job = createRunningJob();

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        arrangeClaimedJob(job);

        when(stableDiffusionClient.generate(
                anyString(),
                anyString(),
                anyInt(),
                anyDouble(),
                isNull(),
                anyBoolean()
        )).thenThrow(
                new StableDiffusionGeneratorBusyException(
                        "Stable Diffusion generator is busy.",
                        new IllegalStateException("Generator occupied")
                )
        );

        worker.processNextJob();

        org.mockito.ArgumentCaptor<Instant> availableAtCaptor =
                org.mockito.ArgumentCaptor.forClass(Instant.class);

        verify(aiJobService).deferImageGenerationForGeneratorBusy(
                eq(jobId),
                eq(leaseToken),
                availableAtCaptor.capture()
        );

        Instant availableAt = availableAtCaptor.getValue();

        assertNotNull(availableAt);

        org.junit.jupiter.api.Assertions.assertTrue(
                availableAt.isAfter(Instant.now().plusSeconds(3)),
                "Deferral should be scheduled approximately five seconds ahead."
        );

        org.junit.jupiter.api.Assertions.assertTrue(
                availableAt.isBefore(Instant.now().plusSeconds(8)),
                "Deferral should not exceed the expected five-second delay."
        );

        // GPU contention is not an inference failure.
        verify(aiJobService, never()).failJobAndMaybeScheduleRetry(
                eq(jobId),
                eq(leaseToken),
                anyString(),
                anyString(),
                any()
        );

        // No preview should be created for a deferred job.
        verifyNoInteractions(
                previewStorage,
                previewCompletionService
        );
    }

    // TEST 2: CONNECTION FAILURE MAY SCHEDULE A RETRY
    // ============================================================

    @Test
    void processNextJob_shouldScheduleRetryWhenConnectionFails() {

        // Arrange.
        AiJob job = createRunningJob();

        UUID jobId = job.getId();
        UUID leaseToken = job.getLeaseToken();

        arrangeClaimedJob(job);

        when(stableDiffusionClient.generate(
                anyString(),
                anyString(),
                anyInt(),
                anyDouble(),
                isNull(),
                anyBoolean()
        )).thenThrow(
                new StableDiffusionClientException(
                        "Stable Diffusion connection was refused.",
                        true
                )
        );


        // Act.
        worker.processNextJob();



        // The retry timestamp must be approximately five seconds ahead.
        // A small timing margin avoids relying on exact execution time.
        org.mockito.ArgumentCaptor<Instant> retryAtCaptor =
                org.mockito.ArgumentCaptor.forClass(Instant.class);

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(jobId),
                eq(leaseToken),
                eq("STABLE_DIFFUSION_REQUEST_FAILED"),
                eq("The image-generation request could not be completed."),
                retryAtCaptor.capture()
        );

        Instant retryAt = retryAtCaptor.getValue();

        assertNotNull(retryAt);
        org.junit.jupiter.api.Assertions.assertTrue(
                retryAt.isAfter(Instant.now().plusSeconds(3)),
                "The first retry should be scheduled approximately five seconds ahead."
        );
        org.junit.jupiter.api.Assertions.assertTrue(
                retryAt.isBefore(Instant.now().plusSeconds(8)),
                "The first retry should not exceed the expected backoff window."
        );

        // No failed generation should produce a preview.
        verifyNoInteractions(
                previewStorage,
                previewCompletionService
        );
    }


    // ============================================================
    // TEST HELPERS
    // ============================================================

    private AiJob createRunningJob() {

        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_GENERATION,
                null,
                REQUEST_PAYLOAD,
                3
        );

        job.markRunning(
                UUID.randomUUID(),
                Instant.now().plusSeconds(120)
        );

        return job;
    }


    private void arrangeClaimedJob(AiJob job) {

        when(aiJobService.claimNextQueuedJob(
                AiJobType.IMAGE_GENERATION
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJobForWorker(
                job.getId(),
                OWNER_ID
        )).thenReturn(job);
    }
}