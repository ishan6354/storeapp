package com.stranger.application.ai.service;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Periodically renews AI job leases while workers are processing jobs.
 *
 * Each heartbeat is associated with a specific job ID and lease token.
 * The token ensures that a worker cannot renew another worker's lease.
 */
@Component
@RequiredArgsConstructor
public class AiJobLeaseHeartbeatService {

    private final AiJobService aiJobService;

    /**
     * How frequently the worker must renew its lease.
     */
    @Value("${storeapp.ai.jobs.lease-renewal-interval-seconds:30}")
    private long renewalIntervalSeconds = 30L;

    /**
     * Maximum permitted lease duration.
     */
    @Value("${storeapp.ai.jobs.lease-duration-seconds:120}")
    private long leaseDurationSeconds = 120L;

    /**
     * Multiple workers can have active leases simultaneously.
     *
     * A small dedicated pool prevents heartbeat work from blocking
     * the application's other scheduled maintenance tasks.
     */
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(
                    2,
                    createThreadFactory()
            );

    /**
     * Creates descriptively named daemon threads for heartbeat tasks.
     */
    private static ThreadFactory createThreadFactory() {

        AtomicInteger threadNumber = new AtomicInteger(1);

        return runnable -> {

            Thread thread = new Thread(
                    runnable,
                    "storeapp-ai-job-heartbeat-" + threadNumber.getAndIncrement()
            );

            thread.setDaemon(true);

            return thread;
        };
    }

    /**
     * Starts heartbeat renewal for a claimed AI job.
     *
     * @param jobId the claimed job identifier
     * @param leaseToken the ownership token generated during claiming
     * @return a lease handle that the worker must close after processing
     */
    public Lease start(UUID jobId, UUID leaseToken) {

        if (jobId == null || leaseToken == null) {
            throw new IllegalArgumentException(
                    "AI job ID and lease token are required."
            );
        }

        if (leaseDurationSeconds <= 0
                || renewalIntervalSeconds <= 0
                || renewalIntervalSeconds >= leaseDurationSeconds) {

            throw new IllegalStateException(
                    "AI lease renewal interval must be positive "
                            + "and smaller than the lease duration."
            );
        }

        AtomicBoolean ownershipLost = new AtomicBoolean(false);

        AtomicReference<RuntimeException> renewalFailure =
                new AtomicReference<>();

        AtomicBoolean closed = new AtomicBoolean(false);

        /*
         * Use fixed delay so the next renewal begins only after the
         * previous renewal operation has finished.
         */
        ScheduledFuture<?> heartbeatTask =
                scheduler.scheduleWithFixedDelay(
                        () -> {

                            // Do not renew a closed or already-failed lease.
                            if (closed.get()
                                    || ownershipLost.get()
                                    || renewalFailure.get() != null) {
                                return;
                            }

                            try {

                                /*
                                 * AiJobService checks the current token,
                                 * job status, and existing lease expiration.
                                 */
                                boolean renewed = aiJobService.renewLease(
                                        jobId,
                                        leaseToken
                                );

                                if (!renewed) {
                                    ownershipLost.set(true);
                                }

                            } catch (RuntimeException exception) {

                                /*
                                 * Record the first renewal failure.
                                 *
                                 * The worker must not assume it still owns
                                 * the job when renewal cannot be confirmed.
                                 */
                                renewalFailure.compareAndSet(
                                        null,
                                        exception
                                );
                            }
                        },
                        renewalIntervalSeconds,
                        renewalIntervalSeconds,
                        TimeUnit.SECONDS
                );

        return new Lease(
                jobId,
                leaseToken,
                heartbeatTask,
                ownershipLost,
                renewalFailure,
                closed
        );
    }

    /**
     * Shut down heartbeat threads when the Spring application stops.
     */
    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }

    /**
     * Represents one worker's ownership of one AI job lease.
     *
     * The worker should use try-with-resources so the heartbeat
     * automatically stops when processing finishes.
     */
    public static final class Lease implements AutoCloseable {

        private final UUID jobId;
        private final UUID leaseToken;

        private final ScheduledFuture<?> heartbeatTask;

        private final AtomicBoolean ownershipLost;

        private final AtomicReference<RuntimeException> renewalFailure;

        private final AtomicBoolean closed;

        private Lease(
                UUID jobId,
                UUID leaseToken,
                ScheduledFuture<?> heartbeatTask,
                AtomicBoolean ownershipLost,
                AtomicReference<RuntimeException> renewalFailure,
                AtomicBoolean closed
        ) {
            this.jobId = jobId;
            this.leaseToken = leaseToken;
            this.heartbeatTask = heartbeatTask;
            this.ownershipLost = ownershipLost;
            this.renewalFailure = renewalFailure;
            this.closed = closed;
        }

        /**
         * Verifies that heartbeat renewal has not failed and
         * ownership has not been lost.
         */
        public void assertOwned() {

            RuntimeException failure = renewalFailure.get();

            if (failure != null) {
                throw new AiJobLeaseLostException(
                        "Could not confirm ownership of AI job " + jobId,
                        failure
                );
            }

            if (ownershipLost.get()) {
                throw new AiJobLeaseLostException(
                        "Lease ownership lost for AI job " + jobId
                );
            }
        }

        /**
         * Indicates whether heartbeat renewal has failed or
         * the worker has lost ownership.
         */
        public boolean hasFailed() {
            return ownershipLost.get()
                    || renewalFailure.get() != null;
        }

        /**
         * Stops renewal when processing finishes.
         */
        @Override
        public void close() {

            if (closed.compareAndSet(false, true)) {
                heartbeatTask.cancel(false);
            }
        }
    }
}