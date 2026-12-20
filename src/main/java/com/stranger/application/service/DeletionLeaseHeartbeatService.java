package com.stranger.application.service;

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

@Service
@RequiredArgsConstructor
public class DeletionLeaseHeartbeatService {

    private final ObjectDeletionCoordinatorService coordinatorService;

    // How frequently the deletion lease should be renewed.
    @Value("${storeapp.deletion.renewal-interval-seconds:60}")
    private long renewalIntervalSeconds;

    // Dedicated threads for renewing deletion leases.
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2);


    public Lease start(
            UUID objectId,
            UUID leaseToken
    ) {

        if (renewalIntervalSeconds <= 0) {
            throw new IllegalStateException(
                    "Deletion renewal interval must be positive."
            );
        }

        // Represents ownership of this deletion operation.
        Lease lease = new Lease();

        // Periodically renew the deletion lease.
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

        lease.attach(task);

        return lease;
    }


    private void renewLease(
            UUID objectId,
            UUID leaseToken,
            Lease lease
    ) {

        // Stop renewing if ownership has already been lost.
        if (lease.hasFailed()) {
            return;
        }

        try {

            boolean renewed = coordinatorService.renewDeletionLease(
                    objectId,
                    leaseToken
            );

            if (!renewed) {
                lease.markLost(
                        new IllegalStateException(
                                "Deletion lease ownership was lost."
                        )
                );
            }

        } catch (RuntimeException exception) {

            // Database or renewal failure means ownership
            // can no longer be guaranteed.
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

            if (hasFailed()) {
                task.cancel(false);
            }
        }


        private void markLost(Throwable cause) {

            if (failure.compareAndSet(null, cause)) {

                ScheduledFuture<?> task = heartbeatTask;

                if (task != null) {
                    task.cancel(false);
                }
            }
        }


        public boolean hasFailed() {
            return failure.get() != null;
        }


        // Must be called before permanently deleting PostgreSQL metadata.
        public void assertOwned() {

            Throwable cause = failure.get();

            if (cause != null) {
                throw new IllegalStateException(
                        "Deletion operation no longer owns its lease.",
                        cause
                );
            }
        }


        // Stop scheduled renewal when deletion finishes.
        @Override
        public void close() {

            ScheduledFuture<?> task = heartbeatTask;

            if (task != null) {
                task.cancel(false);
            }
        }
    }
}