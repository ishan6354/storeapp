package com.stranger.application.ai.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AiJobCancellationTest {

    private static final UUID OWNER_ID = UUID.randomUUID();
    private static final UUID OBJECT_ID = UUID.randomUUID();

    private AiJob createRunningJob(UUID leaseToken, Instant expiration) {

        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_ANALYSIS,
                OBJECT_ID,
                "{}",
                3
        );

        job.markRunning(leaseToken, expiration);

        return job;
    }

    @Test
    void shouldCancelQueuedJobImmediately() {

        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_ANALYSIS,
                OBJECT_ID,
                "{}",
                3
        );

        job.cancel();

        assertEquals(AiJobStatus.CANCELLED, job.getStatus());
        assertNotNull(job.getCancelledAt());
        assertNull(job.getLeaseToken());
        assertNull(job.getLeaseExpiresAt());
    }

    @Test
    void shouldMoveRunningJobToCancellingWithoutClearingLease() {

        UUID token = UUID.randomUUID();

        Instant expiration = Instant.now().plusSeconds(120);

        AiJob job = createRunningJob(token, expiration);

        job.cancel();

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        assertEquals(token, job.getLeaseToken());

        assertEquals(expiration, job.getLeaseExpiresAt());

        assertNull(job.getCancelledAt());
    }

    @Test
    void shouldAllowOriginalWorkerToAcknowledgeCancellation() {

        UUID token = UUID.randomUUID();

        Instant now = Instant.now();

        AiJob job = createRunningJob(
                token,
                now.plusSeconds(120)
        );

        job.cancel();

        boolean acknowledged = job.acknowledgeCancellation(
                token,
                Instant.now()
        );

        assertTrue(acknowledged);

        assertEquals(AiJobStatus.CANCELLED, job.getStatus());

        assertNotNull(job.getCancelledAt());

        assertNull(job.getLeaseToken());

        assertNull(job.getLeaseExpiresAt());
    }

    @Test
    void shouldRejectCancellationAcknowledgementFromAnotherWorker() {

        UUID originalToken = UUID.randomUUID();

        AiJob job = createRunningJob(
                originalToken,
                Instant.now().plusSeconds(120)
        );

        job.cancel();

        boolean acknowledged = job.acknowledgeCancellation(
                UUID.randomUUID(),
                Instant.now()
        );

        assertFalse(acknowledged);

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        assertEquals(originalToken, job.getLeaseToken());
    }

    @Test
    void shouldRejectAcknowledgementAfterLeaseExpiration() {

        UUID token = UUID.randomUUID();

        Instant expiration = Instant.now().plusSeconds(60);

        AiJob job = createRunningJob(token, expiration);

        job.cancel();

        boolean acknowledged = job.acknowledgeCancellation(
                token,
                expiration.plusMillis(1)
        );

        assertFalse(acknowledged);

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());
    }

    @Test
    void shouldAllowOriginalWorkerToRenewLeaseDuringCancellation() {

        UUID token = UUID.randomUUID();

        Instant now = Instant.now();

        AiJob job = createRunningJob(
                token,
                now.plusSeconds(60)
        );

        job.cancel();

        boolean renewed = job.renewLease(
                token,
                now,
                now.plusSeconds(180)
        );

        assertTrue(renewed);

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        assertEquals(token, job.getLeaseToken());
    }

    @Test
    void shouldRejectLeaseRenewalFromAnotherWorkerDuringCancellation() {

        UUID token = UUID.randomUUID();

        Instant now = Instant.now();

        AiJob job = createRunningJob(
                token,
                now.plusSeconds(60)
        );

        job.cancel();

        boolean renewed = job.renewLease(
                UUID.randomUUID(),
                now,
                now.plusSeconds(180)
        );

        assertFalse(renewed);

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        assertEquals(token, job.getLeaseToken());
    }

    @Test
    void shouldPreventNormalCompletionDuringCancellation() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJob(
                token,
                Instant.now().plusSeconds(120)
        );

        job.cancel();

        assertThrows(
                IllegalStateException.class,
                () -> job.complete(null, "Some result")
        );

        assertThrows(
                IllegalStateException.class,
                () -> job.fail("ERROR", "Some failure")
        );

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());
    }

    @Test
    void shouldKeepCancellationPendingForRepeatedRequests() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJob(
                token,
                Instant.now().plusSeconds(120)
        );

        job.cancel();

        assertDoesNotThrow(job::cancel);

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        assertEquals(token, job.getLeaseToken());
    }

    @Test
    void shouldRecoverCancellationAfterLeaseExpiration() {

        UUID token = UUID.randomUUID();

        Instant expiration = Instant.now().plusSeconds(60);

        AiJob job = createRunningJob(token, expiration);

        job.cancel();

        boolean recovered = job.recoverExpiredCancellation(
                expiration.plusMillis(1)
        );

        assertTrue(recovered);

        assertEquals(AiJobStatus.CANCELLED, job.getStatus());

        assertNotNull(job.getCancelledAt());

        assertNull(job.getLeaseToken());

        assertNull(job.getLeaseExpiresAt());
    }


    @Test
    void shouldNotRecoverCancellationWhileLeaseIsActive() {

        UUID token = UUID.randomUUID();

        Instant expiration = Instant.now().plusSeconds(120);

        AiJob job = createRunningJob(token, expiration);

        job.cancel();

        boolean recovered = job.recoverExpiredCancellation(
                Instant.now()
        );

        assertFalse(recovered);

        assertEquals(AiJobStatus.CANCELLING, job.getStatus());

        assertEquals(token, job.getLeaseToken());
    }


    @Test
    void shouldNotRecoverJobThatIsNotCancelling() {

        UUID token = UUID.randomUUID();

        AiJob job = createRunningJob(
                token,
                Instant.now().plusSeconds(120)
        );

        boolean recovered = job.recoverExpiredCancellation(
                Instant.now().plusSeconds(180)
        );

        assertFalse(recovered);

        assertEquals(AiJobStatus.RUNNING, job.getStatus());

        assertEquals(token, job.getLeaseToken());
    }
}