package com.stranger.application.service;

import lombok.RequiredArgsConstructor;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Service
@RequiredArgsConstructor
public class VerificationLeaseHeartbeatService {

    private final DistributedChunkMetadataService metadataService;

    // How frequently the verification lease should be renewed.
    @Value("${storeapp.verification.renewal-interval-seconds:60}")
    private long renewalIntervalSeconds;

    // Dedicated threads for renewing verification leases.
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2);


    public Lease start(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        if (renewalIntervalSeconds <= 0) {
            throw new IllegalStateException(
                    "Verification renewal interval must be positive."
            );
        }

        // Represents ownership of this verification operation.
        Lease lease = new Lease();

        // Periodically renew the lease while verification is running.
        ScheduledFuture<?> task = scheduler.scheduleWithFixedDelay(
                () -> renewLease(
                        objectId,
                        chunkNumber,
                        nodeId,
                        leaseToken,
                        lease
                ),
                renewalIntervalSeconds,
                renewalIntervalSeconds,
                TimeUnit.SECONDS
        );

        lease.attach(task);

        return lease;
    }


    private void renewLease(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken,
            Lease lease
    ) {

        // Stop renewing if this verification has already lost ownership.
        if (lease.hasFailed()) {
            return;
        }

        try {

            boolean renewed = metadataService.renewReplicaVerificationLease(
                    objectId,
                    chunkNumber,
                    nodeId,
                    leaseToken
            );

            // A false result means the token no longer owns the lease.
            if (!renewed) {
                lease.markLost(
                        new IllegalStateException(
                                "Verification lease ownership was lost."
                        )
                );
            }

        } catch (RuntimeException exception) {

            // A database or renewal failure means ownership can no longer
            // be guaranteed.
            lease.markLost(exception);
        }
    }


    // Stop heartbeat threads when the application shuts down.
    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }


    public static class Lease implements AutoCloseable {

        private final AtomicReference<Throwable> failure =
                new AtomicReference<>();

        private volatile ScheduledFuture<?> heartbeatTask;


        private void attach(ScheduledFuture<?> task) {
            this.heartbeatTask = task;

            // Handle the unlikely case where the lease was lost
            // before the scheduled task was attached.
            if (hasFailed()) {
                task.cancel(false);
            }
        }


        private void markLost(Throwable cause) {

            if (failure.compareAndSet(null, cause)) {

                // Stop further renewal attempts after losing ownership.
                ScheduledFuture<?> task = heartbeatTask;

                if (task != null) {
                    task.cancel(false);
                }
            }
        }


        public boolean hasFailed() {
            return failure.get() != null;
        }


        // Called before recording a verification result.
        public void assertOwned() {

            Throwable cause = failure.get();

            if (cause != null) {
                throw new IllegalStateException(
                        "Verification operation no longer owns its lease.",
                        cause
                );
            }
        }


        // Stop the scheduled heartbeat when verification finishes.
        @Override
        public void close() {

            ScheduledFuture<?> task = heartbeatTask;

            if (task != null) {
                task.cancel(false);
            }
        }
    }
}
