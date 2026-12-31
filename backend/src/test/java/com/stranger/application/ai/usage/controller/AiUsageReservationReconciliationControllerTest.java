package com.stranger.application.ai.usage.controller;

import com.stranger.application.ai.usage.dto.AiUsageReservationReconciliationResponse;
import com.stranger.application.ai.usage.dto.ReconcileUncertainAiUsageReservationRequest;

import com.stranger.application.ai.usage.service.AiUsageReservationReconciliationService;

import com.stranger.application.api.GlobalExceptionHandler;

import com.stranger.application.authentication.domain.UserRole;
import com.stranger.application.authentication.security.SecurityConfig;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import org.springframework.mock.web.MockHttpSession;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import org.springframework.web.cors.CorsConfigurationSource;

import java.time.Instant;
import java.util.UUID;

import static org.mockito.Mockito.*;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(AiUsageReservationReconciliationController.class)
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        AiUsageReservationReconciliationControllerTest.TestSecurityConfiguration.class
})
class AiUsageReservationReconciliationControllerTest {

    private static final String ENDPOINT_PREFIX =
            "/api/v1/admin/ai-usage/reservations/";

    private static final UUID RESERVATION_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID ADMINISTRATOR_ID =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID AUDIT_ID =
            UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiUsageReservationReconciliationService reconciliationService;

    @TestConfiguration
    static class TestSecurityConfiguration {

        @Bean
        SecurityContextRepository securityContextRepository() {
            return new HttpSessionSecurityContextRepository();
        }

        @Bean
        CsrfTokenRepository csrfTokenRepository() {
            return new HttpSessionCsrfTokenRepository();
        }

        @Bean
        CorsConfigurationSource corsConfigurationSource() {
            return request -> null;
        }
    }

    private MockHttpSession sessionForRole(UserRole role) {

        StoreAppUserPrincipal principal =
                new StoreAppUserPrincipal(
                        ADMINISTRATOR_ID,
                        "reconciliation-admin@example.test",
                        null,
                        role,
                        true
                );

        SecurityContext context =
                SecurityContextHolder.createEmptyContext();

        context.setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        principal,
                        null,
                        principal.getAuthorities()
                )
        );

        MockHttpSession session = new MockHttpSession();

        session.setAttribute(
                HttpSessionSecurityContextRepository
                        .SPRING_SECURITY_CONTEXT_KEY,
                context
        );

        return session;
    }

    private String endpoint() {
        return ENDPOINT_PREFIX + RESERVATION_ID + "/reconcile";
    }

    private String requestBody() {

        return """
                {
                    "actualInputTokens": 25,
                    "actualOutputTokens": 5,
                    "providerRequestId": "verified-provider-request",
                    "reason": "Verified against provider usage records."
                }
                """;
    }

    @Test
    void shouldRejectUnauthenticatedRequest() throws Exception {

        mockMvc.perform(
                        post(endpoint())
                                .with(csrf())
                                .contentType("application/json")
                                .content(requestBody())
                )
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(reconciliationService);
    }

    @Test
    void shouldRejectRegularUser() throws Exception {

        mockMvc.perform(
                        post(endpoint())
                                .with(csrf())
                                .session(sessionForRole(UserRole.USER))
                                .contentType("application/json")
                                .content(requestBody())
                )
                .andExpect(status().isForbidden());

        verifyNoInteractions(reconciliationService);
    }

    @Test
    void shouldRejectAdministratorRequestWithoutCsrfToken()
            throws Exception {

        mockMvc.perform(
                        post(endpoint())
                                .session(sessionForRole(UserRole.ADMIN))
                                .contentType("application/json")
                                .content(requestBody())
                )
                .andExpect(status().isForbidden());

        verifyNoInteractions(reconciliationService);
    }

    @Test
    void shouldAllowAdministratorToReconcileReservation()
            throws Exception {

        Instant createdAt = Instant.parse("2027-01-01T00:00:00Z");

        ReconcileUncertainAiUsageReservationRequest request =
                new ReconcileUncertainAiUsageReservationRequest(
                        25,
                        5,
                        "verified-provider-request",
                        "Verified against provider usage records."
                );

        AiUsageReservationReconciliationResponse response =
                new AiUsageReservationReconciliationResponse(
                        RESERVATION_ID,
                        AUDIT_ID,
                        "SETTLED",
                        createdAt
                );

        when(reconciliationService.reconcile(
                RESERVATION_ID,
                ADMINISTRATOR_ID,
                request
        )).thenReturn(response);

        mockMvc.perform(
                        post(endpoint())
                                .with(csrf())
                                .session(sessionForRole(UserRole.ADMIN))
                                .contentType("application/json")
                                .content(requestBody())
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservationId")
                        .value(RESERVATION_ID.toString()))
                .andExpect(jsonPath("$.auditId")
                        .value(AUDIT_ID.toString()))
                .andExpect(jsonPath("$.status")
                        .value("SETTLED"));

        verify(reconciliationService).reconcile(
                RESERVATION_ID,
                ADMINISTRATOR_ID,
                request
        );

        verifyNoMoreInteractions(reconciliationService);
    }

    @Test
    void shouldRejectMalformedReservationId() throws Exception {

        mockMvc.perform(
                        post(
                                ENDPOINT_PREFIX
                                        + "not-a-uuid/reconcile"
                        )
                                .with(csrf())
                                .session(sessionForRole(UserRole.ADMIN))
                                .contentType("application/json")
                                .content(requestBody())
                )
                .andExpect(status().isBadRequest());

        verifyNoInteractions(reconciliationService);
    }
}