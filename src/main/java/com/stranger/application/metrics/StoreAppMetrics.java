package com.stranger.application.metrics;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.service.StorageNodeHealthMonitor;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Centralizes custom StoreApp business metrics.
 *
 * Tracks uploads, storage-node availability, replica repairs
 * and object deletions.
 */
@Component
public class StoreAppMetrics {

    // --------------------------------------------------
    // Upload metrics
    // --------------------------------------------------

    private final Counter successfulUploadCompletions;
    private final Counter failedUploadCompletions;


    // --------------------------------------------------
    // Replica repair metrics
    // --------------------------------------------------

    private final Counter replicaRepairAttempts;
    private final Counter successfulReplicaRepairs;
    private final Counter failedReplicaRepairs;

    private final Timer replicaRepairDuration;


    // --------------------------------------------------
    // Object deletion metrics
    // --------------------------------------------------

    private final Counter successfulDeletions;
    private final Counter failedDeletions;

    private final Timer deletionDuration;


    public StoreAppMetrics(
            MeterRegistry meterRegistry,
            StorageNodeHealthMonitor healthMonitor,
            StorageNodeProperties nodeProperties
    ) {

        // --------------------------------------------------
        // 1. Upload completion counters
        // --------------------------------------------------

        successfulUploadCompletions = Counter.builder(
                        "storeapp.upload.completions"
                )
                .description("Number of successful upload completions.")
                .tag("outcome", "success")
                .register(meterRegistry);

        failedUploadCompletions = Counter.builder(
                        "storeapp.upload.completions"
                )
                .description("Number of failed upload completions.")
                .tag("outcome", "failure")
                .register(meterRegistry);


        // --------------------------------------------------
        // 2. Total available storage nodes
        // --------------------------------------------------

        // Reads the existing Redis-backed health information.
        Gauge.builder(
                        "storeapp.storage.nodes.available",
                        healthMonitor,
                        monitor -> monitor.getAvailableNodes().size()
                )
                .description("Number of currently available storage nodes.")
                .register(meterRegistry);


        // --------------------------------------------------
        // 3. Individual storage-node availability
        // --------------------------------------------------

        // Register one gauge for every configured storage node.
        for (StorageNodeProperties.Node node : nodeProperties.nodes()) {

            // Capture this node's ID for its individual gauge.
            String nodeId = node.id();

            Gauge.builder(
                            "storeapp.storage.node.available",
                            healthMonitor,
                            monitor -> monitor.getAvailableNodes()
                                    .stream()
                                    .anyMatch(
                                            availableNode ->
                                                    availableNode.id().equals(nodeId)
                                    ) ? 1.0 : 0.0
                    )
                    .description(
                            "Whether an individual storage node is available."
                    )
                    .tag("node_id", nodeId)
                    .register(meterRegistry);
        }


        // --------------------------------------------------
        // 4. Replica repair counters
        // --------------------------------------------------

        replicaRepairAttempts = Counter.builder(
                        "storeapp.replica.repair.attempts"
                )
                .description("Number of replica repair operations started.")
                .register(meterRegistry);

        successfulReplicaRepairs = Counter.builder(
                        "storeapp.replica.repair.success"
                )
                .description("Number of successfully repaired replicas.")
                .register(meterRegistry);

        failedReplicaRepairs = Counter.builder(
                        "storeapp.replica.repair.failures"
                )
                .description("Number of failed replica repair operations.")
                .register(meterRegistry);


        // --------------------------------------------------
        // 5. Replica repair duration
        // --------------------------------------------------

        replicaRepairDuration = Timer.builder(
                        "storeapp.replica.repair.duration"
                )
                .description("Time taken to complete replica repair operations.")
                .register(meterRegistry);


        // --------------------------------------------------
        // 6. Object deletion counters
        // --------------------------------------------------

        successfulDeletions = Counter.builder(
                        "storeapp.deletions"
                )
                .description("Number of successful object deletions.")
                .tag("outcome", "success")
                .register(meterRegistry);

        failedDeletions = Counter.builder(
                        "storeapp.deletions"
                )
                .description("Number of failed object deletion attempts.")
                .tag("outcome", "failure")
                .register(meterRegistry);


        // --------------------------------------------------
        // 7. Object deletion duration
        // --------------------------------------------------

        deletionDuration = Timer.builder(
                        "storeapp.deletion.duration"
                )
                .description("Time taken to complete object deletion operations.")
                .register(meterRegistry);
    }


    // ==================================================
    // Upload metric methods
    // ==================================================

    /**
     * Records a successfully completed upload.
     */
    public void recordUploadCompletionSuccess() {
        successfulUploadCompletions.increment();
    }

    /**
     * Records a failed upload completion attempt.
     */
    public void recordUploadCompletionFailure() {
        failedUploadCompletions.increment();
    }


    // ==================================================
    // Replica repair metric methods
    // ==================================================

    /**
     * Records a repair operation after successfully acquiring its lease.
     */
    public void recordReplicaRepairAttempt() {
        replicaRepairAttempts.increment();
    }

    /**
     * Records a successfully completed replica repair.
     */
    public void recordReplicaRepairSuccess() {
        successfulReplicaRepairs.increment();
    }

    /**
     * Records a failed replica repair.
     */
    public void recordReplicaRepairFailure() {
        failedReplicaRepairs.increment();
    }

    /**
     * Records the duration of a replica repair operation.
     *
     * @param durationNanos elapsed time in nanoseconds
     */
    public void recordReplicaRepairDuration(long durationNanos) {
        replicaRepairDuration.record(
                durationNanos,
                TimeUnit.NANOSECONDS
        );
    }


    // ==================================================
    // Object deletion metric methods
    // ==================================================

    /**
     * Records a successfully completed object deletion.
     */
    public void recordDeletionSuccess() {
        successfulDeletions.increment();
    }

    /**
     * Records a failed object deletion attempt.
     */
    public void recordDeletionFailure() {
        failedDeletions.increment();
    }

    /**
     * Records the duration of an object deletion operation.
     *
     * @param durationNanos elapsed time in nanoseconds
     */
    public void recordDeletionDuration(long durationNanos) {
        deletionDuration.record(
                durationNanos,
                TimeUnit.NANOSECONDS
        );
    }
}