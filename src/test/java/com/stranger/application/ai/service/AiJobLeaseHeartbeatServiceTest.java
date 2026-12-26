package com.stranger.application.ai.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


/**
 * Tests the AI job lease heartbeat service.
 *
 * These tests use a real heartbeat scheduler and a mocked
 * AiJobService.
 *
 * They verify:
 *
 * 1. Successful periodic lease renewal.
 * 2. Detection of lost lease ownership.
 * 3. Detection of renewal failures.
 * 4. Correct shutdown after processing finishes.
 * 5. Rejection of invalid heartbeat configuration.
 */
@ExtendWith(MockitoExtension.class)
class AiJobLeaseHeartbeatServiceTest {

    @Mock
    private AiJobService aiJobService;

    private AiJobLeaseHeartbeatService heartbeatService;


    @BeforeEach
    void setUp() {

        heartbeatService = new AiJobLeaseHeartbeatService(
                aiJobService
        );
    }


    @AfterEach
    void tearDown() {

        // Prevent heartbeat scheduler threads from leaking between tests.
        heartbeatService.shutdown();
    }


    // ============================================================
    // TEST 1: SUCCESSFUL LEASE RENEWAL
    // ============================================================

    @Test
    void shouldRenewLeasePeriodically() throws Exception {

        UUID jobId = UUID.randomUUID();

        UUID leaseToken = UUID.randomUUID();

        // Use short timing values to keep the test fast.
        configureTiming(1, 5);

        CountDownLatch renewalAttempted = new CountDownLatch(1);

        when(aiJobService.renewLease(jobId, leaseToken))
                .thenAnswer(invocation -> {

                    renewalAttempted.countDown();

                    return true;
                });

        // Start heartbeat renewal.
        try (AiJobLeaseHeartbeatService.Lease lease =
                     heartbeatService.start(jobId, leaseToken)) {

            // Wait for the scheduled renewal operation.
            assertTrue(
                    renewalAttempted.await(3, TimeUnit.SECONDS),
                    "Heartbeat did not attempt lease renewal."
            );

            // The successful renewal must preserve ownership.
            assertFalse(lease.hasFailed());

            assertDoesNotThrow(lease::assertOwned);
        }

        verify(aiJobService, atLeastOnce()).renewLease(
                jobId,
                leaseToken
        );
    }


    // ============================================================
    // TEST 2: LEASE OWNERSHIP LOST
    // ============================================================

    @Test
    void shouldDetectLostLeaseOwnership() throws Exception {

        UUID jobId = UUID.randomUUID();

        UUID leaseToken = UUID.randomUUID();

        configureTiming(1, 5);

        CountDownLatch renewalAttempted = new CountDownLatch(1);

        /*
         * Returning false means the database rejected renewal.
         *
         * This can happen when:
         * - The job was cancelled.
         * - The lease expired.
         * - Another worker now owns the job.
         */
        when(aiJobService.renewLease(jobId, leaseToken))
                .thenAnswer(invocation -> {

                    renewalAttempted.countDown();

                    return false;
                });

        try (AiJobLeaseHeartbeatService.Lease lease =
                     heartbeatService.start(jobId, leaseToken)) {



            assertTrue(
                    renewalAttempted.await(3, TimeUnit.SECONDS),
                    "Heartbeat did not attempt renewal."
            );

            /*
             * The latch is released inside the mocked service,
             * immediately before it returns false.
             *
             * Give the heartbeat thread time to process that response
             * and update the ownershipLost flag.
             */
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(3);

            while (!lease.hasFailed()
                    && System.nanoTime() < deadline) {

                TimeUnit.MILLISECONDS.sleep(5);
            }

// Ownership must eventually be marked as lost.
            assertTrue(
                    lease.hasFailed(),
                    "Heartbeat did not detect lost lease ownership."
            );

            // The worker must no longer consider itself the owner.
            assertThrows(
                    AiJobLeaseLostException.class,
                    lease::assertOwned
            );
        }
    }


    // ============================================================
    // TEST 3: DATABASE RENEWAL FAILURE
    // ============================================================

    @Test
    void shouldDetectLeaseRenewalException() throws Exception {

        UUID jobId = UUID.randomUUID();

        UUID leaseToken = UUID.randomUUID();

        configureTiming(1, 5);

        CountDownLatch renewalAttempted = new CountDownLatch(1);

        when(aiJobService.renewLease(jobId, leaseToken))
                .thenAnswer(invocation -> {

                    renewalAttempted.countDown();

                    throw new IllegalStateException(
                            "Database connection unavailable."
                    );
                });

        try (AiJobLeaseHeartbeatService.Lease lease =
                     heartbeatService.start(jobId, leaseToken)) {

            // Wait until the scheduled heartbeat enters the renewal operation.
            assertTrue(
                    renewalAttempted.await(3, TimeUnit.SECONDS),
                    "Heartbeat did not attempt renewal."
            );

            /*
             * The latch signals that the mock was entered, not that
             * the heartbeat service has finished handling the exception.
             *
             * Wait until the heartbeat thread records the failure.
             */
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(3);

            while (!lease.hasFailed()
                    && System.nanoTime() < deadline) {

                Thread.sleep(10);
            }

            // The heartbeat must eventually record the renewal failure.
            assertTrue(
                    lease.hasFailed(),
                    "Heartbeat did not record the renewal exception."
            );

            // The worker must no longer consider itself the lease owner.
            AiJobLeaseLostException exception = assertThrows(
                    AiJobLeaseLostException.class,
                    lease::assertOwned
            );

            assertNotNull(exception.getCause());

            assertInstanceOf(
                    IllegalStateException.class,
                    exception.getCause()
            );
        }

        verify(aiJobService, atLeastOnce()).renewLease(
                jobId,
                leaseToken
        );
    }


    // ============================================================
    // TEST 4: CLOSING THE LEASE STOPS RENEWAL
    // ============================================================

    @Test
    void shouldStopRenewingAfterLeaseIsClosed() throws Exception {

        UUID jobId = UUID.randomUUID();

        UUID leaseToken = UUID.randomUUID();

        configureTiming(1, 5);

        CountDownLatch firstRenewal = new CountDownLatch(1);

        AtomicInteger renewalCount = new AtomicInteger();

        when(aiJobService.renewLease(jobId, leaseToken))
                .thenAnswer(invocation -> {

                    renewalCount.incrementAndGet();

                    firstRenewal.countDown();

                    return true;
                });

        AiJobLeaseHeartbeatService.Lease lease =
                heartbeatService.start(jobId, leaseToken);

        // Wait until the first renewal has completed.
        assertTrue(
                firstRenewal.await(3, TimeUnit.SECONDS),
                "Initial heartbeat renewal did not occur."
        );

        int countBeforeClose = renewalCount.get();

        assertTrue(countBeforeClose >= 1);

        // Stop the heartbeat.
        lease.close();

        // Closing twice must also be safe.
        lease.close();

        /*
         * Wait longer than one renewal interval.
         * No subsequent renewal should occur.
         */
        Thread.sleep(1300);

        assertEquals(
                countBeforeClose,
                renewalCount.get(),
                "Heartbeat continued after the lease was closed."
        );

        verify(aiJobService, times(countBeforeClose)).renewLease(
                jobId,
                leaseToken
        );
    }


    // ============================================================
    // TEST 5: INVALID HEARTBEAT CONFIGURATION
    // ============================================================

    @Test
    void shouldRejectRenewalIntervalNotSmallerThanLeaseDuration()
            throws Exception {

        UUID jobId = UUID.randomUUID();

        UUID leaseToken = UUID.randomUUID();

        // Equal intervals are invalid.
        configureTiming(5, 5);

        assertThrows(
                IllegalStateException.class,
                () -> heartbeatService.start(jobId, leaseToken)
        );

        verifyNoInteractions(aiJobService);
    }


    // ============================================================
    // TEST 6: MISSING JOB ID OR TOKEN
    // ============================================================

    @Test
    void shouldRejectMissingJobIdOrLeaseToken() {

        assertThrows(
                IllegalArgumentException.class,
                () -> heartbeatService.start(
                        null,
                        UUID.randomUUID()
                )
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> heartbeatService.start(
                        UUID.randomUUID(),
                        null
                )
        );

        verifyNoInteractions(aiJobService);
    }


    // ============================================================
    // TEST HELPER: CONFIGURE HEARTBEAT TIMING
    // ============================================================

    /**
     * Changes the private timing fields for fast unit tests.
     *
     * Production configuration remains unchanged.
     */
    private void configureTiming(
            long renewalIntervalSeconds,
            long leaseDurationSeconds
    ) throws Exception {

        setPrivateField(
                heartbeatService,
                "renewalIntervalSeconds",
                renewalIntervalSeconds
        );

        setPrivateField(
                heartbeatService,
                "leaseDurationSeconds",
                leaseDurationSeconds
        );
    }


    /**
     * Sets a private field using reflection.
     *
     * This avoids changing production configuration simply
     * to accommodate short-running unit tests.
     */
    private void setPrivateField(
            Object target,
            String fieldName,
            Object value
    ) throws Exception {

        Field field = target.getClass().getDeclaredField(fieldName);

        field.setAccessible(true);

        field.set(target, value);
    }
}