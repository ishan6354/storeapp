package com.stranger.application.service;

// Provides the configuration of all storage nodes.
import com.stranger.application.config.StorageNodeProperties;

// Sends HTTP requests to storage nodes.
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


/**
 * Deletes all physical data belonging to a distributed object
 * from every configured storage node.
 *
 * DISTRIBUTED STORAGE
 *
 * StoreApp stores chunks of an object across multiple storage nodes.
 * Each node may contain one or more physical replicas.
 *
 * When an object is deleted, its physical data must be removed
 * from all configured nodes.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Retrieve all configured storage nodes.
 * 2. Send a deletion request to every configured node.
 * 3. Record which nodes successfully completed deletion.
 * 4. Collect failures without stopping the remaining deletion attempts.
 * 5. Report an overall failure if any node could not complete deletion.
 *
 * FAILURE HANDLING
 *
 * Suppose an object exists on three storage nodes.
 *
 * If deletion fails on Node 1, the service still attempts
 * deletion on Nodes 2 and 3.
 *
 * After all attempts finish, any failures are combined
 * into one IOException.
 *
 * The individual exceptions are attached as suppressed exceptions
 * so that their original causes remain available for debugging.
 *
 * IDEMPOTENCY
 *
 * Storage-node deletion is designed to be idempotent.
 *
 * This means requesting deletion of an object that has already
 * been removed should not cause an error merely because
 * the physical data is absent.
 *
 * COORDINATION
 *
 * This service handles physical deletion only.
 *
 * ObjectService coordinates the larger deletion lifecycle,
 * including:
 *
 * - Acquiring the deletion lease.
 * - Starting the lease heartbeat.
 * - Evicting cached metadata.
 * - Calling this service.
 * - Removing PostgreSQL metadata after successful deletion.
 * - Releasing the deletion lease.
 */
@Service
@RequiredArgsConstructor
public class DistributedObjectDeletionService {

    private static final Logger log =
            LoggerFactory.getLogger(DistributedObjectDeletionService.class);


    /*
     * Provides the addresses and identifiers of configured storage nodes.
     */
    private final StorageNodeProperties nodeProperties;


    /*
     * Handles HTTP communication with individual storage nodes.
     *
     * This client performs the actual physical deletion requests.
     */
    private final StorageNodeClient storageNodeClient;


    // ============================================================
    // DISTRIBUTED OBJECT DELETION
    // ============================================================

    /**
     * Deletes all physical data belonging to an object
     * from every configured storage node.
     *
     * DELETION PROCESS
     *
     * 1. Retrieve every configured storage node.
     * 2. Verify that at least one node is configured.
     * 3. Send an independent deletion request to every node.
     * 4. Record individual failures while continuing other attempts.
     * 5. Throw an aggregated IOException if any deletion failed.
     *
     * IMPORTANT:
     *
     * The method attempts deletion on all configured nodes,
     * not only nodes currently marked AVAILABLE in PostgreSQL.
     *
     * This helps remove physical data even when replica metadata
     * is incomplete or a node contains an older physical copy.
     *
     * FAILURE HANDLING
     *
     * Every node is processed independently.
     *
     * If one node fails, the method continues with the others.
     *
     * Once all attempts finish, the method reports any failures
     * together in one IOException.
     *
     * @param objectId unique identifier of the distributed object
     * @throws IOException if no storage nodes are configured
     *         or deletion fails on one or more storage nodes
     */
    public void deleteObjectFromAllNodes(UUID objectId) throws IOException {

        // STEP 1: Retrieve all configured storage nodes.
        List<StorageNodeProperties.Node> nodes =
                nodeProperties.nodes();


        /*
         * STEP 2: Make sure the application knows about
         * at least one storage node.
         *
         * An empty node list means that physical deletion
         * cannot be confirmed.
         *
         * We must not report successful deletion in this situation.
         */
        if (nodes == null || nodes.isEmpty()) {

            throw new IOException(
                    "Cannot delete distributed object. "
                            + "No storage nodes are configured."
            );
        }


        /*
         * Track the IDs of storage nodes where physical deletion failed.
         *
         * These IDs will be included in the final exception message
         * to make troubleshooting easier.
         */
        List<String> failedNodes = new ArrayList<>();


        /*
         * Preserve the original exceptions from individual nodes.
         *
         * We attach these exceptions to the final IOException
         * as suppressed exceptions.
         *
         * This allows developers to inspect the exact reason
         * each storage-node deletion failed.
         */
        List<IOException> failures = new ArrayList<>();


        // STEP 3: Attempt deletion independently on every node.
        for (StorageNodeProperties.Node node : nodes) {

            try {

                /*
                 * Delete all physical data belonging to this object
                 * from the current storage node.
                 *
                 * The storage-node operation is idempotent.
                 */
                storageNodeClient.deleteObject(
                        node,
                        objectId
                );


                // Record a successful physical deletion.
                log.info(
                        "Deleted object {} from storage node {}.",
                        objectId,
                        node.id()
                );

            } catch (RestClientException exception) {

                /*
                 * STEP 4: Record this node's failure.
                 *
                 * We deliberately do not throw immediately.
                 *
                 * The remaining storage nodes must still receive
                 * their deletion requests.
                 */
                failedNodes.add(node.id());


                /*
                 * Wrap the original HTTP-client exception in an IOException.
                 *
                 * This gives the caller a consistent exception type
                 * for distributed deletion failures.
                 *
                 * The original exception is retained as the cause.
                 */
                failures.add(
                        new IOException(
                                "Failed to delete object "
                                        + objectId
                                        + " from storage node "
                                        + node.id(),
                                exception
                        )
                );


                // Log the failure with its original exception.
                log.error(
                        "Failed to delete object {} from storage node {}.",
                        objectId,
                        node.id(),
                        exception
                );
            }
        }


        // ============================================================
        // STEP 5: REPORT THE OVERALL DELETION RESULT
        // ============================================================

        /*
         * If any node failed, distributed deletion is incomplete.
         *
         * We cannot report complete success merely because
         * deletion succeeded on the remaining nodes.
         */
        if (!failures.isEmpty()) {

            // Create one exception containing the IDs of failed nodes.
            IOException deletionException = new IOException(
                    "Distributed deletion incomplete for object "
                            + objectId
                            + ". Failed storage nodes: "
                            + failedNodes
            );


            /*
             * Attach every individual failure to the main exception.
             *
             * This preserves the original causes for debugging
             * while giving the calling service one exception to handle.
             */
            failures.forEach(deletionException::addSuppressed);


            // Notify the caller that distributed deletion was incomplete.
            throw deletionException;
        }


        /*
         * All configured storage nodes successfully processed
         * their deletion requests.
         */
        log.info(
                "Successfully deleted object {} from all {} storage nodes.",
                objectId,
                nodes.size()
        );
    }
}