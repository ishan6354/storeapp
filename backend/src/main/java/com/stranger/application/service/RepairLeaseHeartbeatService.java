package com.stranger.application.service;

import com.stranger.application.exception.ObjectStateConflictException;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import java.util.concurrent.atomic.AtomicReference;

@Service
public class RepairLeaseHeartbeatService {

    private final DistributedChunkMetadataService metadataService;

    private final long leaseMinutes;
    private final long renewalIntervalSeconds;

    // Dedicated background threads for renewing repair leases.
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, runnable -> {

                Thread thread = new Thread(
                        runnable,
                        "storeapp-repair-lease-heartbeat"
                );

                // Do not prevent application shutdown if a heartbeat is running.
                thread.setDaemon(true);

                return thread;
            });

    public RepairLeaseHeartbeatService(
            DistributedChunkMetadataService metadataService,

            @Value("${storeapp.repair.lease-minutes:30}")
            long leaseMinutes,

            @Value("${storeapp.repair.renewal-interval-seconds:60}")
            long renewalIntervalSeconds
    ) {

        this.metadataService = metadataService;
        this.leaseMinutes = leaseMinutes;
        this.renewalIntervalSeconds = renewalIntervalSeconds;

        // Validate configuration before accepting repair operations.
        if (leaseMinutes <= 0 || renewalIntervalSeconds <= 0) {
            throw new IllegalArgumentException(
                    "Repair lease duration and renewal interval must be positive."
            );
        }

        if (Duration.ofSeconds(renewalIntervalSeconds)
                .compareTo(Duration.ofMinutes(leaseMinutes)) >= 0) {

            throw new IllegalArgumentException(
                    "Repair renewal interval must be shorter than the lease duration."
            );
        }
    }

    public Lease start(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Remember the first renewal failure.
        // The repair must not finalize if ownership can no longer be confirmed.
        AtomicReference<RuntimeException> renewalFailure =
                new AtomicReference<>();

        // Schedule periodic lease renewal.
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                () -> {

                    // Stop attempting renewal after the first recorded failure.
                    if (renewalFailure.get() != null) {
                        return;
                    }

                    try {

                        // Extend the lease from the current time.
                        Instant newLeaseUntil = Instant.now().plus(
                                Duration.ofMinutes(leaseMinutes)
                        );

                        metadataService.renewRepairLease(
                                objectId,
                                chunkNumber,
                                nodeId,
                                leaseToken,
                                newLeaseUntil
                        );

                    } catch (RuntimeException exception) {

                        // Record the failure for the main repair thread.
                        renewalFailure.compareAndSet(null, exception);
                    }

                },
                renewalIntervalSeconds,
                renewalIntervalSeconds,
                TimeUnit.SECONDS
        );

        return new Lease(future, renewalFailure);
    }

    // Shut down the heartbeat executor when the coordinator stops.
    @PreDestroy
    public void shutdown() {

        scheduler.shutdownNow();
    }

    // Represents the heartbeat associated with one repair operation.
    public static class Lease implements AutoCloseable {

        private final ScheduledFuture<?> future;

        private final AtomicReference<RuntimeException> renewalFailure;

        private Lease(
                ScheduledFuture<?> future,
                AtomicReference<RuntimeException> renewalFailure
        ) {

            this.future = future;
            this.renewalFailure = renewalFailure;
        }

        // Check whether the background heartbeat encountered a failure.
        public void assertOwned() {

            RuntimeException failure = renewalFailure.get();

            if (failure != null) {

                throw new ObjectStateConflictException(
                        "Repair lease renewal failed. "
                                + "The repair operation cannot safely continue."
                );
            }
        }

        // Stop renewing the lease when the repair operation finishes.
        @Override
        public void close() {

            future.cancel(false);
        }
    }
}
