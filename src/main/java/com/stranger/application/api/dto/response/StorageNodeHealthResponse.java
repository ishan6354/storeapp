package com.stranger.application.api.dto.response;

import java.time.Instant;

/**
 * Represents the health information received from a storage node.
 *
 * RESPONSIBILITY
 *
 * The coordinator uses this record to understand whether a storage node
 * is operational and capable of accepting storage operations.
 *
 * DATA FLOW
 *
 * 1. StorageNodeClient sends an HTTP request to the storage node.
 * 2. The storage node returns health information as JSON.
 * 3. Jackson converts that JSON into this record.
 * 4. StorageNodeHealthMonitor evaluates the returned information.
 *
 * HEALTH EVALUATION
 *
 * The coordinator checks:
 *
 * - Whether the responding node has the expected identity.
 * - Whether the application status is UP.
 * - Whether the storage filesystem is writable.
 * - Whether sufficient storage space is available.
 *
 * A node must also pass a separate readiness check before
 * the coordinator considers it available.
 *
 * WHY THIS IS A RECORD
 *
 * This class represents data received from another service.
 * It does not need to manage mutable state or implement
 * business operations.
 *
 * Java records automatically provide the constructor,
 * component accessors, equals(), hashCode() and toString().
 *
 * @param nodeId unique identifier of the responding storage node
 * @param status overall application health status
 * @param timestamp time associated with the health response
 * @param storageWritable whether the storage filesystem supports writes
 * @param sufficientSpace whether enough storage space remains
 * @param usableSpaceBytes amount of currently usable storage space in bytes
 * @param detail human-readable explanation of the health status
 */
public record StorageNodeHealthResponse(

        // Identifies which storage node produced this response.
        String nodeId,

        // Overall application health status, typically UP or DOWN.
        String status,

        // Timestamp associated with the reported health information.
        Instant timestamp,

        // Indicates whether the node's storage filesystem is writable.
        boolean storageWritable,

        // Indicates whether the node has enough storage capacity.
        boolean sufficientSpace,

        // Actual available storage capacity, measured in bytes.
        long usableSpaceBytes,

        // Additional information explaining the reported health status.
        String detail

) {
}