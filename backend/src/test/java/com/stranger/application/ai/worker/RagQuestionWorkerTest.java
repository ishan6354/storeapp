package com.stranger.application.ai.worker;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagAnswerResponse;
import com.stranger.application.ai.rag.client.RagAnswerSource;

import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.service.RagRetrievalService;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobLeaseLostException;
import com.stranger.application.ai.service.AiJobService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


@ExtendWith(MockitoExtension.class)
class RagQuestionWorkerTest {

    private static final UUID OWNER_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OBJECT_ID =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID VERSION_ID =
            UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final String QUESTION =
            "What is the document retention period?";

    @Mock
    private AiJobService aiJobService;

    @Mock
    private RagRetrievalService retrievalService;

    private AiJobLeaseHeartbeatService heartbeatService;

    private RagQuestionWorker worker;

    private tools.jackson.databind.ObjectMapper objectMapper;


    @BeforeEach
    void setUp() {

        objectMapper = JsonMapper.builder().build();

        heartbeatService = new AiJobLeaseHeartbeatService(
                aiJobService
        );

        worker = new RagQuestionWorker(
                aiJobService,
                retrievalService,
                heartbeatService,
                objectMapper
        );
    }


    @AfterEach
    void tearDown() {
        heartbeatService.shutdown();
    }


    // ============================================================
    // TEST HELPERS
    // ============================================================

    private AiJob createRunningJob(String requestPayload) {

        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.RAG_QUESTION,
                null,
                requestPayload,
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
                AiJobType.RAG_QUESTION
        )).thenReturn(Optional.of(job));

        when(aiJobService.getJob(
                job.getId(),
                OWNER_ID
        )).thenReturn(job);
    }


    private RagAnswerResponse successfulAnswer() {

        RagAnswerSource source = new RagAnswerSource(
                "S1",
                OBJECT_ID,
                VERSION_ID,
                1,
                "retention-policy.pdf",
                3,
                "Records must be retained for seven years.",
                List.of()
        );

        return new RagAnswerResponse(
                "The retention period is seven years [S1].",
                true,
                List.of(source),
                false
        );
    }


    // ============================================================
    // TEST 1: EMPTY QUEUE
    // ============================================================

    @Test
    void shouldDoNothingWhenQuestionQueueIsEmpty() {

        when(aiJobService.claimNextQueuedJob(
                AiJobType.RAG_QUESTION
        )).thenReturn(Optional.empty());

        worker.processNextJob();

        verify(aiJobService).claimNextQueuedJob(
                AiJobType.RAG_QUESTION
        );

        verifyNoInteractions(retrievalService);
    }


    // ============================================================
    // TEST 2: SUCCESSFUL ANSWER GENERATION
    // ============================================================

    @Test
    void shouldGenerateAndPersistAnswerWithVerifiedSources() throws Exception {

        AiJob job = createRunningJob(
                """
                {
                    "question": "What is the document retention period?",
                    "topK": 5,
                    "sourceType": "DOCUMENT"
                }
                """
        );

        arrangeClaimedJob(job);

        UUID leaseToken = job.getLeaseToken();

        RagAnswerResponse answer = successfulAnswer();

        when(retrievalService.answer(
                OWNER_ID,
                QUESTION,
                null,
                5,
                DocumentSourceType.DOCUMENT
        )).thenReturn(answer);

        worker.processNextJob();

        ArgumentCaptor<String> payloadCaptor =
                ArgumentCaptor.forClass(String.class);

        verify(aiJobService).completeJob(
                eq(job.getId()),
                eq(leaseToken),
                isNull(),
                payloadCaptor.capture()
        );

        JsonNode result = objectMapper.readTree(
                payloadCaptor.getValue()
        );

        assertEquals(
                "The retention period is seven years [S1].",
                result.path("answer").asText()
        );

        assertTrue(
                result.path("hasSufficientEvidence").asBoolean()
        );

        assertEquals(
                1,
                result.path("sources").size()
        );

        assertEquals(
                "S1",
                result.path("sources").get(0)
                        .path("sourceId").asText()
        );

        assertEquals(
                VERSION_ID.toString(),
                result.path("sources").get(0)
                        .path("indexVersionId").asText()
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
    // TEST 3: INSUFFICIENT EVIDENCE
    // ============================================================

    @Test
    void shouldCompleteJobWhenEvidenceIsInsufficient() throws Exception {

        AiJob job = createRunningJob(
                "{\"question\":\"Find information about an unknown topic.\"}"
        );

        arrangeClaimedJob(job);

        UUID leaseToken = job.getLeaseToken();

        RagAnswerResponse answer = new RagAnswerResponse(
                "There is insufficient evidence in the indexed documents.",
                false,
                List.of(),
                false
        );

        when(retrievalService.answer(
                OWNER_ID,
                "Find information about an unknown topic.",
                null,
                5,
                null
        )).thenReturn(answer);

        worker.processNextJob();

        ArgumentCaptor<String> payloadCaptor =
                ArgumentCaptor.forClass(String.class);

        verify(aiJobService).completeJob(
                eq(job.getId()),
                eq(leaseToken),
                isNull(),
                payloadCaptor.capture()
        );

        JsonNode result = objectMapper.readTree(
                payloadCaptor.getValue()
        );

        assertFalse(
                result.path("hasSufficientEvidence").asBoolean()
        );

        assertEquals(
                0,
                result.path("sources").size()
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
    // TEST 4: INVALID QUESTION PARAMETERS
    // ============================================================

    @Test
    void shouldNotRetryMalformedQuestionParameters() {

        AiJob job = createRunningJob("{invalid-json");

        arrangeClaimedJob(job);

        UUID leaseToken = job.getLeaseToken();

        worker.processNextJob();

        verify(retrievalService, never()).answer(
                any(),
                anyString(),
                any(),
                anyInt(),
                any()
        );

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(leaseToken),
                eq("INVALID_RAG_QUESTION_REQUEST"),
                anyString(),
                isNull()
        );

        verify(aiJobService, never()).completeJob(
                any(UUID.class),
                any(UUID.class),
                isNull(),
                anyString()
        );
    }


    // ============================================================
    // TEST 5: TRANSIENT PYTHON FAILURE
    // ============================================================

    @Test
    void shouldScheduleRetryWhenAnswerGenerationFails() {

        AiJob job = createRunningJob(
                "{\"question\":\"What is the document retention period?\"}"
        );

        arrangeClaimedJob(job);

        UUID leaseToken = job.getLeaseToken();

        when(retrievalService.answer(
                OWNER_ID,
                QUESTION,
                null,
                5,
                null
        )).thenThrow(
                new IllegalStateException(
                        "Python RAG service is temporarily unavailable."
                )
        );

        worker.processNextJob();

        verify(aiJobService).failJobAndMaybeScheduleRetry(
                eq(job.getId()),
                eq(leaseToken),
                eq("RAG_QUESTION_FAILED"),
                anyString(),
                argThat(retryAt ->
                        retryAt != null
                                && retryAt.isAfter(Instant.now())
                                && retryAt.isBefore(
                                Instant.now().plusSeconds(10)
                        )
                )
        );

        verify(aiJobService, never()).completeJob(
                any(UUID.class),
                any(UUID.class),
                isNull(),
                anyString()
        );
    }


    // ============================================================
    // TEST 6: CANCELLATION DURING ANSWER GENERATION
    // ============================================================

    @Test
    void shouldAcknowledgeCancellationDuringAnswerGeneration() {

        AiJob job = createRunningJob(
                "{\"question\":\"What is the document retention period?\"}"
        );

        arrangeClaimedJob(job);

        UUID leaseToken = job.getLeaseToken();

        when(aiJobService.acknowledgeCancellation(
                job.getId(),
                leaseToken
        )).thenAnswer(invocation -> {

            boolean acknowledged = job.acknowledgeCancellation(
                    leaseToken,
                    Instant.now()
            );

            assertTrue(acknowledged);

            return job;
        });

        when(retrievalService.answer(
                OWNER_ID,
                QUESTION,
                null,
                5,
                null
        )).thenAnswer(invocation -> {

            // Simulate a cancellation request during the external call.
            job.cancel();

            return successfulAnswer();
        });

        worker.processNextJob();

        assertEquals(
                com.stranger.application.ai.domain.AiJobStatus.CANCELLED,
                job.getStatus()
        );

        verify(aiJobService).acknowledgeCancellation(
                job.getId(),
                leaseToken
        );

        verify(aiJobService, never()).completeJob(
                any(UUID.class),
                any(UUID.class),
                isNull(),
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
    // TEST 7: LEASE LOSS DURING COMPLETION
    // ============================================================

    @Test
    void shouldNotRetryOrFailWhenCompletionRejectsLeaseOwnership() {

        AiJob job = createRunningJob(
                "{\"question\":\"What is the document retention period?\"}"
        );

        arrangeClaimedJob(job);

        UUID leaseToken = job.getLeaseToken();

        when(retrievalService.answer(
                OWNER_ID,
                QUESTION,
                null,
                5,
                null
        )).thenReturn(successfulAnswer());

        when(aiJobService.completeJob(
                eq(job.getId()),
                eq(leaseToken),
                isNull(),
                anyString()
        )).thenThrow(
                new AiJobLeaseLostException(
                        "Worker no longer owns this AI job."
                )
        );

        worker.processNextJob();

        verify(aiJobService).completeJob(
                eq(job.getId()),
                eq(leaseToken),
                isNull(),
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
}