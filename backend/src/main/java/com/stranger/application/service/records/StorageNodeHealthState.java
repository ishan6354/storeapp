package com.stranger.application.service.records;

import java.time.Instant;

/**
 * Represents the latest health information known by the coordinator
 * about a particular storage node.
 *
 * WHY THIS RECORD EXISTS
 *
 * StoreApp periodically checks whether its storage nodes are operational.
 *
 * Each check produces a StorageNodeHealthState.
 *
 * RedisNodeHealthRegistry stores this record as JSON so that other
 * application services can retrieve the latest health information.
 *
 * EXAMPLE
 *
 * nodeId       = "storage-node-1"
 * available    = true
 * lastCheckedAt = 2026-12-21T12:00:00Z
 * detail       = "Storage node is operational."
 *
 * This is a Java record, which means Java automatically generates:
 *
 * - A constructor.
 * - An accessor for each component.
 * - equals().
 * - hashCode().
 * - toString().
 *
 * Records are useful for representing data that should be carried
 * between application components without requiring a mutable entity.
 *
 * @param nodeId unique identifier of the storage node
 * @param available whether the latest health check considers the node healthy
 * @param lastCheckedAt time at which the latest health check started
 * @param detail human-readable explanation of the health result
 */
public record StorageNodeHealthState(

        // Identifies which storage node this health information belongs to.
        String nodeId,

        // True only when the node passes the coordinator's health checks.
        boolean available,

        // Timestamp used to identify when this health information was generated.
        Instant lastCheckedAt,

        // Explains the health result, particularly when the node is unavailable.
        String detail

) {
}