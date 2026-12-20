package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.storage.StorageNodeClient;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class DistributedObjectDeletionService {

    private static final Logger log =
            LoggerFactory.getLogger(DistributedObjectDeletionService.class);

    private final StorageNodeProperties nodeProperties;

    private final StorageNodeClient storageNodeClient;


    public void deleteObjectFromAllNodes(UUID objectId) throws IOException {

        // Retrieve every configured storage node.
        List<StorageNodeProperties.Node> nodes = nodeProperties.nodes();

        // Never consider deletion successful if no storage nodes are configured.
        if (nodes == null || nodes.isEmpty()) {
            throw new IOException(
                    "Cannot delete distributed object. No storage nodes are configured."
            );
        }

        // Collect node IDs where physical deletion failed.
        List<String> failedNodes = new ArrayList<>();

        // Preserve individual failures for debugging.
        List<IOException> failures = new ArrayList<>();

        // Attempt deletion independently on every configured node.
        for (StorageNodeProperties.Node node : nodes) {

            try {

                // Delete all physical data belonging to this object on this node.
                // The storage-node operation is designed to be idempotent.
                storageNodeClient.deleteObject(
                        node,
                        objectId
                );

                log.info(
                        "Deleted object {} from storage node {}.",
                        objectId,
                        node.id()
                );

            } catch (RestClientException exception) {

                // Record the failure but continue with the remaining nodes.
                failedNodes.add(node.id());

                failures.add(
                        new IOException(
                                "Failed to delete object "
                                        + objectId
                                        + " from storage node "
                                        + node.id(),
                                exception
                        )
                );

                log.error(
                        "Failed to delete object {} from storage node {}.",
                        objectId,
                        node.id(),
                        exception
                );
            }
        }

        // Do not report successful distributed deletion if even one node failed.
        if (!failures.isEmpty()) {

            IOException deletionException = new IOException(
                    "Distributed deletion incomplete for object "
                            + objectId
                            + ". Failed storage nodes: "
                            + failedNodes
            );

            // Attach individual node failures to the main exception.
            failures.forEach(deletionException::addSuppressed);

            throw deletionException;
        }

        log.info(
                "Successfully deleted object {} from all {} storage nodes.",
                objectId,
                nodes.size()
        );
    }
}
