package com.stranger.application.service;

import com.stranger.application.service.records.ChunkAvailabilityAssessment;

import java.util.List;
import java.util.UUID;

public record ObjectAvailabilityAssessment(

        UUID objectId,

        ObjectAvailabilityStatus status,

        int totalChunks,

        int healthyChunks,

        int degradedChunks,

        int temporarilyUnavailableChunks,

        int noVerifiedCopyChunks,

        int confirmedLostChunks,

        // Detailed assessment of each individual chunk.
        List<ChunkAvailabilityAssessment> chunks

) {}