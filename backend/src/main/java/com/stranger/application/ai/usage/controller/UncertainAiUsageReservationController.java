package com.stranger.application.ai.usage.controller;

import com.stranger.application.ai.usage.dto.UncertainAiUsageReservationPageResponse;
import com.stranger.application.ai.usage.dto.UncertainAiUsageReservationResponse;
import com.stranger.application.ai.usage.service.AiUsageReservationReportingService;

import lombok.RequiredArgsConstructor;


import org.springframework.http.ResponseEntity;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only administrative reporting for uncertain AI reservations.
 *
 * SecurityConfig restricts this endpoint to ROLE_ADMIN.
 */
@RestController
@RequestMapping("/api/v1/admin/ai-usage/reservations")
@RequiredArgsConstructor
public class UncertainAiUsageReservationController {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final AiUsageReservationReportingService reportingService;

    /**
     * GET /api/v1/admin/ai-usage/reservations/uncertain
     */
    @GetMapping("/uncertain")
    public ResponseEntity<UncertainAiUsageReservationPageResponse>
    getUncertainReservations(

            @RequestParam(defaultValue = "0")
            int page,

            @RequestParam(defaultValue = "20")
            int size

    ) {

        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            return ResponseEntity.badRequest().build();
        }

        var result = reportingService.findUncertainReservations(
                page,
                size
        );

        return ResponseEntity.ok(
                UncertainAiUsageReservationPageResponse.from(result)
        );
    }
}
