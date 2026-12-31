package com.stranger.application.ai.usage.controller;

import com.stranger.application.ai.usage.dto.AiUsageReservationReconciliationResponse;
import com.stranger.application.ai.usage.dto.ReconcileUncertainAiUsageReservationRequest;

import com.stranger.application.ai.usage.service.AiUsageReservationReconciliationService;

import com.stranger.application.authentication.security.StoreAppUserPrincipal;

import org.springframework.http.ResponseEntity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Administrator-only reconciliation of uncertain AI usage reservations.
 *
 * SecurityConfig already restricts /api/v1/admin/** to ROLE_ADMIN.
 */
@RestController
@RequestMapping("/api/v1/admin/ai-usage/reservations")
public class AiUsageReservationReconciliationController {

    private final AiUsageReservationReconciliationService reconciliationService;

    public AiUsageReservationReconciliationController(
            AiUsageReservationReconciliationService reconciliationService
    ) {
        this.reconciliationService = reconciliationService;
    }

    /**
     * POST /api/v1/admin/ai-usage/reservations/{reservationId}/reconcile
     */
    @PostMapping("/{reservationId}/reconcile")
    public ResponseEntity<AiUsageReservationReconciliationResponse> reconcile(
            @PathVariable UUID reservationId,
            @RequestBody ReconcileUncertainAiUsageReservationRequest request,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) {

        AiUsageReservationReconciliationResponse response =
                reconciliationService.reconcile(
                        reservationId,
                        principal.userId(),
                        request
                );

        return ResponseEntity.ok(response);
    }
}
