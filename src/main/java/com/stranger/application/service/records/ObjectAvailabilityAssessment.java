package com.stranger.application.service.records;

import com.stranger.application.service.ObjectAvailabilityStatus;

import java.util.UUID;


/**
 * Contains the overall availability assessment of a stored object.
 *
 * ChunkAvailabilityService creates this record after examining
 * every chunk belonging to the object.
 *
 * Individual chunk statuses are used to calculate the aggregate
 * counts, but are not retained in this record.
 *
 * This keeps the object-level assessment small and focused.
 *
 * @param objectId unique identifier of the object
 * @param status overall availability classification
 * @param totalChunks total number of chunks
 * @param healthyChunks number of healthy chunks
 * @param degradedChunks number of degraded chunks
 * @param temporarilyUnavailableChunks number of temporarily unavailable chunks
 * @param noVerifiedCopyChunks number of chunks without a verified copy
 * @param confirmedLostChunks number of chunks confirmed lost
 */
public record ObjectAvailabilityAssessment(

        UUID objectId,

        ObjectAvailabilityStatus status,

        int totalChunks,

        int healthyChunks,

        int degradedChunks,

        int temporarilyUnavailableChunks,

        int noVerifiedCopyChunks,

        int confirmedLostChunks

) {
}