package com.stranger.application.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


class DeletionLeaseHeartbeatServiceTest {

    private ObjectDeletionCoordinatorService coordinatorService;

    private DeletionLeaseHeartbeatService heartbeatService;

    private UUID objectId;

    private UUID leaseToken;


    @BeforeEach
    void setUp() {

        // Mock the coordinator because these tests focus on heartbeat behaviour.
        coordinatorService = mock(ObjectDeletionCoordinatorService.class);

        heartbeatService = new DeletionLeaseHeartbeatService(
                coordinatorService
        );

        objectId = UUID.randomUUID();

        leaseToken = UUID.randomUUID();

        // Use a short interval so tests do not need to wait 60 seconds.
        ReflectionTestUtils.setField(
                heartbeatService,
                "renewalIntervalSeconds",
                1L
        );
    }


    @AfterEach
    void tearDown() {

        // Stop scheduler threads after every test.
        heartbeatService.shutdown();
    }


    // ============================================================
    // 1. SUCCESSFUL LEASE RENEWAL
    // ============================================================

    @Test
    void shouldRenewLeasePeriodically() {

        when(coordinatorService.renewDeletionLease(objectId, leaseToken))
                .thenReturn(true);

        DeletionLeaseHeartbeatService.Lease lease =
                heartbeatService.start(objectId, leaseToken);

        try {

            // Wait until the scheduled renewal happens.
            verify(coordinatorService, timeout(3000))
                    .renewDeletionLease(objectId, leaseToken);

            // Successful renewal must not mark the heartbeat as failed.
            assertFalse(lease.hasFailed());

            // Ownership should still be considered valid.
            assertDoesNotThrow(lease::assertOwned);

        } finally {

            lease.close();
        }
    }


    // ============================================================
    // 2. RENEWAL RETURNS FALSE
    // ============================================================

    @Test
    void shouldMarkLeaseAsLostWhenRenewalReturnsFalse() {

        when(coordinatorService.renewDeletionLease(objectId, leaseToken))
                .thenReturn(false);

        DeletionLeaseHeartbeatService.Lease lease =
                heartbeatService.start(objectId, leaseToken);

        try {

            // Wait until the failed renewal is recorded.
            verify(coordinatorService, timeout(3000))
                    .renewDeletionLease(objectId, leaseToken);

            assertTrue(lease.hasFailed());

            // Ownership verification must now fail.
            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    lease::assertOwned
            );

            assertEquals(
                    "Deletion operation no longer owns its lease.",
                    exception.getMessage()
            );

            // The original ownership-loss reason must be preserved.
            assertNotNull(exception.getCause());

            assertEquals(
                    "Deletion lease ownership was lost.",
                    exception.getCause().getMessage()
            );

        } finally {

            lease.close();
        }
    }


    // ============================================================
    // 3. RENEWAL THROWS AN EXCEPTION
    // ============================================================

    @Test
    void shouldMarkLeaseAsLostWhenRenewalThrowsException() {

        RuntimeException databaseException =
                new RuntimeException("Database connection failed.");

        when(coordinatorService.renewDeletionLease(objectId, leaseToken))
                .thenThrow(databaseException);

        DeletionLeaseHeartbeatService.Lease lease =
                heartbeatService.start(objectId, leaseToken);

        try {

            // Wait for the scheduler to execute the renewal.
            verify(coordinatorService, timeout(3000))
                    .renewDeletionLease(objectId, leaseToken);

            assertTrue(lease.hasFailed());

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    lease::assertOwned
            );

            // The original database exception must be preserved.
            assertSame(
                    databaseException,
                    exception.getCause()
            );

        } finally {

            lease.close();
        }
    }


    // ============================================================
    // 4. CLOSING LEASE CANCELS FUTURE RENEWALS
    // ============================================================

    @Test
    void shouldStopRenewalWhenLeaseIsClosed() throws InterruptedException {

        when(coordinatorService.renewDeletionLease(objectId, leaseToken))
                .thenReturn(true);

        DeletionLeaseHeartbeatService.Lease lease =
                heartbeatService.start(objectId, leaseToken);

        // Stop the heartbeat before its first scheduled execution.
        lease.close();

        // Wait longer than the configured renewal interval.
        TimeUnit.MILLISECONDS.sleep(1500);

        // No renewal should have happened.
        verify(coordinatorService, never())
                .renewDeletionLease(objectId, leaseToken);
    }


    // ============================================================
    // 5. INVALID RENEWAL INTERVAL
    // ============================================================

    @Test
    void shouldRejectNonPositiveRenewalInterval() {

        ReflectionTestUtils.setField(
                heartbeatService,
                "renewalIntervalSeconds",
                0L
        );

        assertThrows(
                IllegalStateException.class,
                () -> heartbeatService.start(objectId, leaseToken)
        );

        verifyNoInteractions(coordinatorService);
    }


    // ============================================================
    // 6. LEASE REMAINS HEALTHY AFTER SUCCESSFUL RENEWAL
    // ============================================================

    @Test
    void shouldAllowOwnershipCheckWhenRenewalSucceeds() {

        when(coordinatorService.renewDeletionLease(objectId, leaseToken))
                .thenReturn(true);

        DeletionLeaseHeartbeatService.Lease lease =
                heartbeatService.start(objectId, leaseToken);

        try {

            verify(coordinatorService, timeout(3000))
                    .renewDeletionLease(objectId, leaseToken);

            assertFalse(lease.hasFailed());

            assertDoesNotThrow(lease::assertOwned);

        } finally {

            lease.close();
        }
    }
}