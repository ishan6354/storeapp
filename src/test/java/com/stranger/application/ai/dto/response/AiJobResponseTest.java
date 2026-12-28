package com.stranger.application.ai.dto.response;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobType;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AiJobResponseTest {

    @Test
    void shouldHideImageAnalysisDescription() {

        AiJob job = createCompletedJob(
                AiJobType.IMAGE_ANALYSIS,
                "A cat sitting on a chair."
        );

        AiJobResponse response = AiJobResponse.from(job);

        assertNull(response.resultPayload());
    }

    @Test
    void shouldHideImageIndexingPayload() {

        AiJob job = createCompletedJob(
                AiJobType.IMAGE_INDEXING,
                "Internal image indexing metadata."
        );

        AiJobResponse response = AiJobResponse.from(job);

        assertNull(response.resultPayload());
    }

    @Test
    void shouldPreservePublicRagQuestionResult() {

        String answer = "The document describes cloud storage.";

        AiJob job = createCompletedJob(
                AiJobType.RAG_QUESTION,
                answer
        );

        AiJobResponse response = AiJobResponse.from(job);

        assertEquals(answer, response.resultPayload());
    }

    private AiJob createCompletedJob(
            AiJobType jobType,
            String resultPayload
    ) {

        AiJob job = new AiJob(
                UUID.randomUUID(),
                jobType,
                UUID.randomUUID(),
                "{}",
                3
        );

        job.markRunning();
        job.complete(null, resultPayload);

        return job;
    }
}