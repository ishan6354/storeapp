package com.stranger.application.ai.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AiJobDeferralTest {

    private static final UUID OWNER_ID = UUID.randomUUID();

    private AiJob createRunningJob(UUID leaseToken) {

        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_GENERATION,
                null,
                "{}",
                3
        );

        job.markRunning(
                leaseToken,
                Instant.now().plusSeconds(300)
        );

        return job;
    }

    @Test
    void shouldDeferRunningJobAndRestoreConsumedAttempt() {

        UUID leaseToken = UUID.randomUUID();
        AiJob job = createRunningJob(leaseToken);

        job.updateProgress(35, "Generating image");

        Instant availableAt = Instant.now().plusSeconds(10);
        String statusMessage = "Waiting for Stable Diffusion capacity.";

        job.deferBeforeInference(availableAt, statusMessage);

        assertEquals(AiJobStatus.QUEUED, job.getStatus());
        assertEquals(0, job.getAttemptCount());

        assertNull(job.getLeaseToken());
        assertNull(job.getLeaseExpiresAt());

        assertEquals(availableAt, job.getAvailableAt());
        assertEquals(0, job.getProgressPercent());
        assertEquals(statusMessage, job.getStatusMessage());
    }

    @Test
    void shouldRejectDeferralWhenJobIsNotRunning() {

        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_GENERATION,
                null,
                "{}",
                3
        );

        assertThrows(
                IllegalStateException.class,
                () -> job.deferBeforeInference(
                        Instant.now().plusSeconds(10),
                        "Waiting for Stable Diffusion capacity."
                )
        );

        assertEquals(AiJobStatus.QUEUED, job.getStatus());
        assertEquals(0, job.getAttemptCount());
    }

    @Test
    void shouldRejectPastAvailabilityWithoutChangingJobState() {

        UUID leaseToken = UUID.randomUUID();
        AiJob job = createRunningJob(leaseToken);

        assertThrows(
                IllegalArgumentException.class,
                () -> job.deferBeforeInference(
                        Instant.now().minusSeconds(10),
                        "Waiting for Stable Diffusion capacity."
                )
        );

        assertEquals(AiJobStatus.RUNNING, job.getStatus());
        assertEquals(1, job.getAttemptCount());
        assertEquals(leaseToken, job.getLeaseToken());
    }

    @Test
    void shouldRejectMissingAvailabilityWithoutChangingJobState() {

        UUID leaseToken = UUID.randomUUID();
        AiJob job = createRunningJob(leaseToken);

        assertThrows(
                IllegalArgumentException.class,
                () -> job.deferBeforeInference(
                        null,
                        "Waiting for Stable Diffusion capacity."
                )
        );

        assertEquals(AiJobStatus.RUNNING, job.getStatus());
        assertEquals(1, job.getAttemptCount());
        assertEquals(leaseToken, job.getLeaseToken());
    }

    @Test
    void shouldRejectBlankStatusMessageWithoutChangingJobState() {

        UUID leaseToken = UUID.randomUUID();
        AiJob job = createRunningJob(leaseToken);

        assertThrows(
                IllegalArgumentException.class,
                () -> job.deferBeforeInference(
                        Instant.now().plusSeconds(10),
                        " "
                )
        );

        assertEquals(AiJobStatus.RUNNING, job.getStatus());
        assertEquals(1, job.getAttemptCount());
        assertEquals(leaseToken, job.getLeaseToken());
    }
}