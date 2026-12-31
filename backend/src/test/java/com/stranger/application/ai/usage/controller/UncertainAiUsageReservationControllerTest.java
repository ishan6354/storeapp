package com.stranger.application.ai.usage.controller;

import com.stranger.application.ai.usage.dto.UncertainAiUsageReservationResponse;
import com.stranger.application.ai.usage.service.AiUsageReservationReportingService;

import com.stranger.application.api.GlobalExceptionHandler;

import com.stranger.application.authentication.security.SecurityConfig;


import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import org.springframework.mock.web.MockHttpSession;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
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

import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(UncertainAiUsageReservationController.class)
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        UncertainAiUsageReservationControllerTest.TestSecurityConfiguration.class
})
class UncertainAiUsageReservationControllerTest {

    private static final String ENDPOINT =
            "/api/v1/admin/ai-usage/reservations/uncertain";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiUsageReservationReportingService reportingService;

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

    private MockHttpSession sessionForRole(String authority) {

        MockHttpSession session = new MockHttpSession();

        SecurityContext context =
                SecurityContextHolder.createEmptyContext();

        context.setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "test-admin",
                        null,
                        List.of(new SimpleGrantedAuthority(authority))
                )
        );

        session.setAttribute(
                HttpSessionSecurityContextRepository
                        .SPRING_SECURITY_CONTEXT_KEY,
                context
        );

        return session;
    }

    @Test
    void shouldRejectUnauthenticatedRequest() throws Exception {

        mockMvc.perform(get(ENDPOINT))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(reportingService);
    }

    @Test
    void shouldRejectRegularUser() throws Exception {

        mockMvc.perform(
                        get(ENDPOINT)
                                .session(sessionForRole("ROLE_USER"))
                )
                .andExpect(status().isForbidden());

        verifyNoInteractions(reportingService);
    }

    @Test
    void shouldAllowAdministratorToReadUncertainReservations()
            throws Exception {

        Instant now = Instant.now();

        UncertainAiUsageReservationResponse reservation =
                new UncertainAiUsageReservationResponse(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "DOCUMENT_INDEXING",
                        null,
                        null,
                        "OPENAI",
                        "test-model",
                        "EMBEDDING",
                        1,
                        100,
                        "request-admin-test",
                        now.minusSeconds(60),
                        now.minusSeconds(30),
                        30_000
                );

        Page<UncertainAiUsageReservationResponse> page =
                new PageImpl<>(
                        List.of(reservation),
                        PageRequest.of(0, 20),
                        1
                );

        when(reportingService.findUncertainReservations(0, 20))
                .thenReturn(page);

        mockMvc.perform(
                        get(ENDPOINT)
                                .session(sessionForRole("ROLE_ADMIN"))
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(
                        jsonPath("$.content[0].providerRequestId")
                                .value("request-admin-test")
                )
                .andExpect(
                        jsonPath("$.content[0].reservedTokens")
                                .value(100)
                )
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.first").value(true))
                .andExpect(jsonPath("$.last").value(true));

        verify(reportingService).findUncertainReservations(0, 20);
    }

    @Test
    void shouldRejectPageSizeAboveMaximum() throws Exception {

        mockMvc.perform(
                        get(ENDPOINT)
                                .param("size", "101")
                                .session(sessionForRole("ROLE_ADMIN"))
                )
                .andExpect(status().isBadRequest());

        verifyNoInteractions(reportingService);
    }
}
