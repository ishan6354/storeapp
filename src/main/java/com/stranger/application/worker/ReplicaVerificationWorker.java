package com.stranger.application.worker;

import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ReplicaVerificationProjection;

import com.stranger.application.service.ReplicaVerificationResult;
import com.stranger.application.service.ReplicaVerificationService;
import com.stranger.application.service.StorageNodeHealthMonitor;

import com.stranger.application.config.StorageNodeProperties;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;


/**
 * Background worker responsible for scheduling replica integrity checks.
 *
 * StoreApp stores multiple physical copies of each logical chunk.
 *
 * Although PostgreSQL records where these copies should exist,
 * it cannot guarantee that the physical files still contain
 * the correct data.
 *
 * This worker periodically identifies replicas that need checking
 * and delegates their verification to ReplicaVerificationService.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Retrieve storage nodes currently considered healthy.
 * 2. Find replicas on those nodes that are due for verification.
 * 3. Retrieve a limited batch of candidates from PostgreSQL.
 * 4. Verify each replica independently.
 * 5. Log the outcome of each verification attempt.
 *
 * VERIFICATION OUTCOMES
 *
 * VERIFIED:
 * The physical chunk exists and its integrity checks passed.
 *
 * MISSING:
 * The physical chunk does not exist on the storage node.
 *
 * CORRUPT:
 * The physical chunk exists but failed its integrity checks.
 *
 * STALE_RESULT:
 * The verification operation no longer owns the lease,
 * so its result must not overwrite newer metadata.
 *
 * SKIPPED_UNHEALTHY:
 * The storage node is unavailable.
 *
 * SKIPPED_ALREADY_CLAIMED:
 * Another worker already owns the verification operation.
 *
 * FAILURE ISOLATION
 *
 * Each replica is processed independently.
 * A failure affecting one replica must not prevent the worker
 * from checking the remaining replicas in its batch.
 *
 * IMPORTANT:
 *
 * This worker does not download chunks or calculate checksums.
 * ReplicaVerificationService performs those operations.
 */
@Component
@RequiredArgsConstructor
public class ReplicaVerificationWorker {

    private static final Logger log =
            LoggerFactory.getLogger(ReplicaVerificationWorker.class);

    private final ObjectChunkReplicaRepository replicaRepository;

    private final ReplicaVerificationService verificationService;

    private final StorageNodeHealthMonitor healthMonitor;

    // Maximum number of replicas checked in one verification cycle.
    @Value("${storeapp.verification.batch-size:50}")
    private int batchSize;


    /**
     * Periodically finds and verifies replicas that are due for checking.
     *
     * The method follows this sequence:
     *
     * 1. Retrieve currently healthy storage nodes.
     * 2. Stop the verification cycle if no nodes are healthy.
     * 3. Extract node IDs for the database query.
     * 4. Retrieve a limited batch of replicas due for verification.
     * 5. Ask ReplicaVerificationService to verify each replica.
     * 6. Log the individual verification results.
     *
     * Each replica is processed independently. An unexpected
     * exception does not stop the remaining verification attempts.
     *
     * SCHEDULING:
     *
     * The default fixed delay is 300000 milliseconds (5 minutes).
     * The application configuration can override this value.
     *
     * BATCH SIZE:
     *
     * The default maximum batch size is 50 replicas.
     *
     * @see ReplicaVerificationService
     */

    @Scheduled(
            fixedDelayString = "${storeapp.verification.interval-ms:300000}"
    )
    public void verifyReplicas() {

        // Retrieve storage nodes currently reported as healthy by Redis.
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();

        // We cannot verify replicas on nodes that are currently unavailable.
        if (healthyNodes.isEmpty()) {
            log.warn("Replica verification skipped. No healthy storage nodes.");
            return;
        }

        // Extract node IDs for the repository query.
        List<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .toList();

        // Retrieve the next batch of replicas requiring verification.
        List<ReplicaVerificationProjection> replicas =
                replicaRepository.findNextReplicasForVerification(
                        healthyNodeIds,
                        batchSize
                );

        if (replicas.isEmpty()) {
            log.debug("No replicas require verification.");
            return;
        }

        log.info(
                "Found {} replicas for integrity verification.",
                replicas.size()
        );

        // Verify each replica independently.
        for (ReplicaVerificationProjection replica : replicas) {

            try {

                ReplicaVerificationResult result =
                        verificationService.verifyReplica(
                                replica.getObjectId(),
                                replica.getChunkNumber(),
                                replica.getNodeId(),
                                replica.getExpectedSizeBytes(),
                                replica.getExpectedChecksumSha256()
                        );

                // Log the outcome of each verification attempt.
                switch (result) {

                    case VERIFIED -> log.debug(
                            "Replica verified successfully: object={}, chunk={}, node={}",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );

                    case MISSING -> log.error(
                            "Replica confirmed missing: object={}, chunk={}, node={}",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );

                    case CORRUPT -> log.error(
                            "Replica integrity verification failed: object={}, chunk={}, node={}",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );

                    case STALE_RESULT -> log.debug(
                            "Ignoring stale verification result: object={}, chunk={}, node={}",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );

                    case SKIPPED_UNHEALTHY -> log.debug(
                            "Verification skipped because node {} is unhealthy.",
                            replica.getNodeId()
                    );

                    case SKIPPED_ALREADY_CLAIMED -> log.debug(
                            "Verification skipped because another process claimed object={}, chunk={}, node={}",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );
                }

            } catch (IOException | RuntimeException exception) {

                // A failure affecting one replica must not stop
                // verification of the remaining replicas.
                log.error(
                        "Replica verification failed unexpectedly: object={}, chunk={}, node={}",
                        replica.getObjectId(),
                        replica.getChunkNumber(),
                        replica.getNodeId(),
                        exception
                );
            }
        }
    }
}
