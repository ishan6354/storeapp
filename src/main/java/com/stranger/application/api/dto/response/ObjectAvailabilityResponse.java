package com.stranger.application.api.dto.response;

import com.stranger.application.service.ObjectAvailabilityAssessment;
import com.stranger.application.service.ObjectAvailabilityStatus;

import java.util.UUID;

public record ObjectAvailabilityResponse(

        UUID objectId,

        ObjectAvailabilityStatus status,

        int totalChunks,

        int healthyChunks,

        int degradedChunks,

        int temporarilyUnavailableChunks,

        int noVerifiedCopyChunks,

        int confirmedLostChunks

) {

    // Convert the internal availability assessment into an API response.
    public static ObjectAvailabilityResponse from(
            ObjectAvailabilityAssessment assessment
    ) {
        return new ObjectAvailabilityResponse(
                assessment.objectId(),
                assessment.status(),
                assessment.totalChunks(),
                assessment.healthyChunks(),
                assessment.degradedChunks(),
                assessment.temporarilyUnavailableChunks(),
                assessment.noVerifiedCopyChunks(),
                assessment.confirmedLostChunks()
        );
    }
}
