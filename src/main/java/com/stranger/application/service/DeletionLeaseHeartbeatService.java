package com.stranger.application.service;

// Tells Spring to call shutdown() when the application is destroyed.
import jakarta.annotation.PreDestroy;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;


/**
 * Keeps object-deletion leases alive while physical deletion is running.
 *
 * WHY THIS SERVICE EXISTS
 *
 * Deleting an object from distributed storage can take time.
 *
 * During this operation, the coordinator owns a temporary deletion lease.
 * If that lease expires before deletion finishes, another coordinator
 * could attempt to acquire ownership of the same object.
 *
 * This service prevents normal long-running deletions from losing
 * their leases by periodically renewing them.
 *
 *
 * HOW IT WORKS
 *
 * 1. ObjectService acquires a deletion lease.
 * 2. ObjectService calls start() with the object ID and lease token.
 * 3. This service schedules periodic lease renewals.
 * 4. The deletion operation continues.
 * 5. If renewal fails, the Lease records the failure.
 * 6. Before deleting PostgreSQL metadata, ObjectService calls
 *    assertOwned() to verify that ownership was not lost.
 * 7. When deletion finishes, close() stops scheduled renewal.
 *
 *
 * THREADING
 *
 * Lease renewal runs on background scheduler threads.
 *
 * The deletion request itself runs independently.
 * AtomicReference and volatile are used in Lease to safely
 * communicate renewal failures between these threads.
 */
@Service
@RequiredArgsConstructor
public class DeletionLeaseHeartbeatService {

    /*
     * Handles database-backed deletion lease operations.
     *
     * The heartbeat calls renewDeletionLease() periodically.
     */
    private final ObjectDeletionCoordinatorService coordinatorService;


    /*
     * Controls how frequently a deletion lease is renewed.
     *
     * Default: 60 seconds.
     */
    @Value("${storeapp.deletion.renewal-interval-seconds:60}")
    private long renewalIntervalSeconds;


    /*
     * Runs lease-renewal tasks in the background.
     *
     * Two threads allow multiple deletion operations to renew
     * their leases concurrently.
     *
     * The scheduler is shut down when the Spring application closes.
     */
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2);


    // ============================================================
    // START A DELETION HEARTBEAT
    // ============================================================

    /**
     * Starts periodic renewal for one object's deletion lease.
     *
     * @param objectId ID of the object being deleted
     * @param leaseToken token identifying the current lease owner
     * @return a Lease handle used to check ownership and stop renewal
     *
     * @throws IllegalStateException if the renewal interval is invalid
     */
    public Lease start(
            UUID objectId,
            UUID leaseToken
    ) {

        /*
         * A zero or negative interval would produce an invalid
         * renewal schedule.
         */
        if (renewalIntervalSeconds <= 0) {

            throw new IllegalStateException(
                    "Deletion renewal interval must be positive."
            );
        }


        /*
         * Create a handle representing the health of this heartbeat.
         *
         * The handle records whether a renewal operation fails.
         */
        Lease lease = new Lease();


        /*
         * Schedule periodic renewal.
         *
         * scheduleWithFixedDelay() means:
         *
         * - Wait renewalIntervalSeconds before the first execution.
         * - Execute renewLease().
         * - After it finishes, wait the same delay before running again.
         *
         * The task keeps running until it is cancelled or the
         * application shuts down.
         */
        ScheduledFuture<?> task = scheduler.scheduleWithFixedDelay(
                () -> renewLease(
                        objectId,
                        leaseToken,
                        lease
                ),
                renewalIntervalSeconds,
                renewalIntervalSeconds,
                TimeUnit.SECONDS
        );


        /*
         * Connect the scheduled task to its Lease handle.
         *
         * The handle needs this reference so that it can cancel
         * the task if renewal fails or deletion finishes.
         */
        lease.attach(task);


        // Return the handle to the calling deletion operation.
        return lease;
    }


    // ============================================================
    // RENEW THE DELETION LEASE
    // ============================================================

    /**
     * Attempts to renew an object's deletion lease.
     *
     * This method is private because the scheduler invokes it
     * automatically after start() schedules the task.
     *
     * @param objectId ID of the object being deleted
     * @param leaseToken token identifying the lease owner
     * @param lease handle that stores heartbeat failure state
     */
    private void renewLease(
            UUID objectId,
            UUID leaseToken,
            Lease lease
    ) {

        /*
         * If an earlier renewal already failed, there is no reason
         * to attempt another renewal.
         */
        if (lease.hasFailed()) {
            return;
        }


        try {

            /*
             * Ask the coordinator to extend the database-backed lease.
             *
             * The coordinator verifies that this token still belongs
             * to the current lease owner.
             */
            boolean renewed = coordinatorService.renewDeletionLease(
                    objectId,
                    leaseToken
            );


            /*
             * A false result means ownership could not be verified.
             *
             * The heartbeat must treat this as lease loss.
             */
            if (!renewed) {

                lease.markLost(
                        new IllegalStateException(
                                "Deletion lease ownership was lost."
                        )
                );
            }

        } catch (RuntimeException exception) {

            /*
             * A database or application failure means the heartbeat
             * cannot guarantee that the lease is still valid.
             *
             * Record the failure so that assertOwned() can prevent
             * unsafe database metadata deletion later.
             */
            lease.markLost(exception);
        }
    }


    // ============================================================
    // APPLICATION SHUTDOWN
    // ============================================================

    /**
     * Stops the scheduler when the Spring application shuts down.
     *
     * Without this lifecycle cleanup, background scheduler threads
     * could remain active while the application is closing.
     */
    @PreDestroy
    public void shutdown() {

        // Stop scheduled renewal tasks and interrupt active tasks.
        scheduler.shutdownNow();
    }


    // ============================================================
    // LEASE HANDLE
    // ============================================================

    /**
     * Represents the heartbeat and ownership state of one deletion.
     *
     * ObjectService uses this handle to:
     *
     * - Check whether renewal failed.
     * - Verify ownership before deleting database metadata.
     * - Stop renewal when the deletion operation finishes.
     *
     * Implements AutoCloseable so it can be used with
     * Java's try-with-resources statement.
     *
     * The first renewal failure is retained for diagnostics.
     */
    public static class Lease implements AutoCloseable {

        /*
         * Stores the first heartbeat failure.
         *
         * null means no renewal failure has been recorded.
         *
         * AtomicReference provides thread-safe access because
         * the scheduler and deletion-request thread both use this field.
         */
        private final AtomicReference<Throwable> failure =
                new AtomicReference<>();


        /*
         * Reference to the scheduled renewal task.
         *
         * volatile ensures that changes made by one thread
         * are visible to another thread.
         */
        private volatile ScheduledFuture<?> heartbeatTask;


        // ========================================================
        // ATTACH THE SCHEDULED TASK
        // ========================================================

        /**
         * Connects the scheduler task to this Lease handle.
         *
         * @param task scheduled heartbeat task
         */
        private void attach(ScheduledFuture<?> task) {

            this.heartbeatTask = task;


            /*
             * Check whether the lease was already marked as lost.
             *
             * If it was, immediately stop the newly attached task.
             *
             * This also protects against a failure being recorded
             * before the task reference is attached.
             */
            if (hasFailed()) {
                task.cancel(false);
            }
        }


        // ========================================================
        // RECORD LEASE OWNERSHIP LOSS
        // ========================================================

        /**
         * Records the first failure that makes lease ownership uncertain.
         *
         * @param cause reason the lease was considered lost
         */
        private void markLost(Throwable cause) {

            /*
             * Store the cause only if no previous failure was recorded.
             *
             * compareAndSet() prevents a later failure from replacing
             * the original reason for losing ownership.
             */
            if (failure.compareAndSet(null, cause)) {

                ScheduledFuture<?> task = heartbeatTask;


                /*
                 * Stop future renewal attempts.
                 *
                 * cancel(false) does not interrupt a task that is
                 * already executing.
                 */
                if (task != null) {
                    task.cancel(false);
                }
            }
        }


        // ========================================================
        // CHECK HEARTBEAT FAILURE
        // ========================================================

        /**
         * Checks whether a renewal failure has been recorded.
         *
         * @return true if the heartbeat has failed; otherwise false
         */
        public boolean hasFailed() {

            return failure.get() != null;
        }


        // ========================================================
        // VERIFY OWNERSHIP BEFORE COMPLETING DELETION
        // ========================================================

        /**
         * Ensures that the deletion operation has not lost its lease.
         *
         * ObjectService must call this before permanently deleting
         * PostgreSQL metadata.
         *
         * @throws IllegalStateException if renewal failed
         */
        public void assertOwned() {

            // Retrieve the recorded renewal failure, if one exists.
            Throwable cause = failure.get();


            /*
             * If a failure exists, ownership can no longer be guaranteed.
             *
             * Prevent the calling service from completing metadata deletion.
             *
             * The original failure is attached as the cause so that
             * developers can investigate why renewal failed.
             */
            if (cause != null) {

                throw new IllegalStateException(
                        "Deletion operation no longer owns its lease.",
                        cause
                );
            }
        }


        // ========================================================
        // STOP HEARTBEAT
        // ========================================================

        /**
         * Stops scheduled renewal when the deletion operation finishes.
         *
         * Called automatically when this Lease is used in a
         * try-with-resources statement.
         */
        @Override
        public void close() {

            ScheduledFuture<?> task = heartbeatTask;


            if (task != null) {

                /*
                 * Stop future executions.
                 *
                 * Do not interrupt an already-running renewal operation.
                 */
                task.cancel(false);
            }
        }
    }
}