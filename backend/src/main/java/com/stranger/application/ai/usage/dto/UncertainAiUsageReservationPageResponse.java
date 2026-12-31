package com.stranger.application.ai.usage.dto;

import org.springframework.data.domain.Page;

import java.util.List;

/**
 * Stable pagination response for uncertain AI usage reservations.
 */
public record UncertainAiUsageReservationPageResponse(
        List<UncertainAiUsageReservationResponse> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean first,
        boolean last
) {

    public static UncertainAiUsageReservationPageResponse from(
            Page<UncertainAiUsageReservationResponse> result
    ) {

        return new UncertainAiUsageReservationPageResponse(
                result.getContent(),
                result.getNumber(),
                result.getSize(),
                result.getTotalElements(),
                result.getTotalPages(),
                result.isFirst(),
                result.isLast()
        );
    }
}
