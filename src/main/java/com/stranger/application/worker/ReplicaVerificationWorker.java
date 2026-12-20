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
