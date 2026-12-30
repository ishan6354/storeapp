package com.stranger.application.service;


/**
 * Represents the overall availability condition of a distributed object.
 *
 * WHY THIS ENUM EXISTS
 *
 * StoreApp divides distributed objects into smaller chunks.
 *
 * Each chunk has its own availability condition, determined by
 * the availability of its physical replicas.
 *
 * An object can contain many chunks, so StoreApp needs a single
 * status representing the condition of the complete object.
 *
 * ChunkAvailabilityService examines the availability of every chunk
 * and determines which overall status should be assigned.
 *
 *
 * AVAILABLE STATUSES
 *
 * HEALTHY:
 * Every chunk has the required number of healthy replicas.
 *
 * DEGRADED:
 * At least one chunk has a healthy copy, but its number of healthy
 * replicas is below the configured replication factor.
 *
 * TEMPORARILY_UNAVAILABLE:
 * At least one chunk cannot currently be accessed because its
 * available replicas are hosted on unreachable storage nodes.
 *
 * NO_VERIFIED_COPY:
 * At least one chunk has no verified usable copy, but StoreApp
 * has not established that all recorded copies are permanently lost.
 *
 * CONFIRMED_LOSS:
 * At least one chunk has all its recorded replicas confirmed
 * missing or corrupt.
 *
 *
 * STATUS PRIORITY
 *
 * An object can have multiple problematic chunks.
 *
 * When that happens, ChunkAvailabilityService applies this priority:
 *
 * CONFIRMED_LOSS
 * TEMPORARILY_UNAVAILABLE
 * NO_VERIFIED_COPY
 * DEGRADED
 * HEALTHY
 *
 * The first applicable condition determines the overall object status.
 *
 *
 * WHY USE AN ENUM?
 *
 * An enum restricts the status to a predefined set of valid values.
 *
 * This prevents different services from inventing inconsistent
 * status strings such as:
 *
 * "healthy", "Healthy", "HEALTHY", "partially_healthy".
 *
 * Every component uses the same five predefined values.
 */
public enum ObjectAvailabilityStatus {

    /*
     * Every chunk has the required number of healthy replicas.
     *
     * The object satisfies its configured replication requirement.
     */
    HEALTHY,


    /*
     * At least one chunk has a healthy replica, but not enough
     * healthy replicas to satisfy the configured replication factor.
     *
     * The object remains accessible, but its redundancy is reduced.
     */
    DEGRADED,


    /*
     * At least one chunk has replicas on currently unreachable
     * storage nodes, preventing that chunk from being accessed.
     *
     * This condition may be temporary if the storage nodes recover.
     */
    TEMPORARILY_UNAVAILABLE,


    /*
     * At least one chunk has no verified usable copy.
     *
     * However, StoreApp cannot yet establish that every recorded
     * replica is permanently missing or corrupt.
     */
    NO_VERIFIED_COPY,


    /*
     * At least one chunk has every recorded replica confirmed
     * as either MISSING or CORRUPT.
     *
     * The object cannot currently be reconstructed from its
     * recorded replicas.
     */
    CONFIRMED_LOSS
}