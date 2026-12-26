package com.stranger.application.ai.controller;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.api.GlobalExceptionHandler;
import com.stranger.application.authentication.domain.UserRole;
import com.stranger.application.authentication.security.SecurityConfig;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import org.springframework.http.MediaType;

import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;

import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import org.springframework.web.cors.CorsConfigurationSource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;


/**
 * Tests the actual HTTP behaviour of the AI job controller.
 *
 * These tests use Spring MVC and the actual Spring Security
 * filter chain, while mocking the business service.
 *
 * This verifies:
 *
 * 1. AI job creation.
 * 2. Job retrieval.
 * 3. Paginated job listing.
 * 4. Job cancellation.
 * 5. Authentication requirements.
 * 6. CSRF protection.
 * 7. Authenticated user identity propagation.
 */
@WebMvcTest(AiJobController.class)
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        AiJobControllerTest.TestSecurityConfiguration.class
})
class AiJobControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CsrfTokenRepository csrfTokenRepository;

    @MockitoBean
    private AiJobService aiJobService;


    // Consistent user identity for the tests.
    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final UUID OBJECT_ID = UUID.randomUUID();


    @BeforeEach
    void setUp() {
        // No additional setup is necessary.
    }


    // ============================================================
    // TEST SECURITY DEPENDENCIES
    // ============================================================

    /**
     * Provides lightweight security dependencies.
     *
     * The actual SecurityConfig authorization rules remain active.
     */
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


    // ============================================================
    // 1. CREATE AI JOB
    // ============================================================

    @Test
    void shouldCreateAiJobSuccessfully() throws Exception {

        String jobParameters =
                "{\"question\":\"Describe this image\"}";

        String requestBody = """
                {
                    "jobType": "IMAGE_ANALYSIS",
                    "inputObjectId": "%s",
                    "parameters": {
                        "question": "Describe this image"
                    }
                }
                """.formatted(OBJECT_ID);


        AiJob job = new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_ANALYSIS,
                OBJECT_ID,
                jobParameters,
                3
        );


        when(aiJobService.createJob(
                OWNER_ID,
                AiJobType.IMAGE_ANALYSIS,
                OBJECT_ID,
                jobParameters
        )).thenReturn(job);


        MockHttpSession session = authenticatedSession();


        mockMvc.perform(
                        post("/api/ai/jobs")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )

                .andExpect(status().isCreated())

                .andExpect(header().string(
                        "Location",
                        "/api/ai/jobs/" + job.getId()
                ))

                .andExpect(jsonPath("$.id")
                        .value(job.getId().toString()))

                .andExpect(jsonPath("$.jobType")
                        .value("IMAGE_ANALYSIS"))

                .andExpect(jsonPath("$.status")
                        .value("QUEUED"))

                .andExpect(jsonPath("$.inputObjectId")
                        .value(OBJECT_ID.toString()))

                .andExpect(jsonPath("$.progressPercent")
                        .value(0));


        // Verify that the authenticated user's ID was used.
        verify(aiJobService).createJob(
                OWNER_ID,
                AiJobType.IMAGE_ANALYSIS,
                OBJECT_ID,
                jobParameters
        );
    }


    // ============================================================
    // 2. GET AI JOB
    // ============================================================

    @Test
    void shouldRetrieveAiJobSuccessfully() throws Exception {

        AiJob job = createQueuedJob();

        when(aiJobService.getJob(
                job.getId(),
                OWNER_ID
        )).thenReturn(job);


        mockMvc.perform(
                        get("/api/ai/jobs/{jobId}", job.getId())
                                .session(authenticatedSession())
                )

                .andExpect(status().isOk())

                .andExpect(jsonPath("$.id")
                        .value(job.getId().toString()))

                .andExpect(jsonPath("$.status")
                        .value("QUEUED"))

                .andExpect(jsonPath("$.jobType")
                        .value("IMAGE_ANALYSIS"));


        verify(aiJobService).getJob(
                job.getId(),
                OWNER_ID
        );
    }


    // ============================================================
    // 3. LIST AI JOBS
    // ============================================================

    @Test
    void shouldListAiJobsSuccessfully() throws Exception {

        AiJob job = createQueuedJob();

        Page<AiJob> jobs = new PageImpl<>(
                List.of(job),
                PageRequest.of(0, 20),
                1
        );


        when(aiJobService.listJobs(
                OWNER_ID,
                0,
                20
        )).thenReturn(jobs);


        mockMvc.perform(
                        get("/api/ai/jobs")
                                .param("page", "0")
                                .param("size", "20")
                                .session(authenticatedSession())
                )

                .andExpect(status().isOk())

                .andExpect(jsonPath("$.content.length()")
                        .value(1))

                .andExpect(jsonPath("$.content[0].id")
                        .value(job.getId().toString()))

                .andExpect(jsonPath("$.content[0].status")
                        .value("QUEUED"))

                .andExpect(jsonPath("$.totalElements")
                        .value(1));


        verify(aiJobService).listJobs(
                OWNER_ID,
                0,
                20
        );
    }


    // ============================================================
    // 4. CANCEL AI JOB
    // ============================================================

    @Test
    void shouldCancelAiJobSuccessfully() throws Exception {

        AiJob job = createQueuedJob();

        // Simulate the service returning a cancelled job.
        job.cancel();


        when(aiJobService.cancelJob(
                job.getId(),
                OWNER_ID
        )).thenReturn(job);


        MockHttpSession session = authenticatedSession();


        mockMvc.perform(
                        delete("/api/ai/jobs/{jobId}", job.getId())
                                .session(session)
                                .with(withCsrf(session))
                )

                .andExpect(status().isOk())

                .andExpect(jsonPath("$.id")
                        .value(job.getId().toString()))

                .andExpect(jsonPath("$.status")
                        .value("CANCELLED"));


        verify(aiJobService).cancelJob(
                job.getId(),
                OWNER_ID
        );
    }


    // ============================================================
    // 5. REJECT UNAUTHENTICATED REQUEST
    // ============================================================

    @Test
    void shouldRejectUnauthenticatedRequests() throws Exception {

        mockMvc.perform(
                        get("/api/ai/jobs")
                )

                .andExpect(status().isUnauthorized())

                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ));


        // The controller must not execute.
        verifyNoInteractions(aiJobService);
    }


    // ============================================================
    // 6. REJECT POST WITHOUT CSRF TOKEN
    // ============================================================

    @Test
    void shouldRejectJobCreationWithoutCsrfToken() throws Exception {

        MockHttpSession session = authenticatedSession();

        String requestBody = """
                {
                    "jobType": "IMAGE_GENERATION",
                    "parameters": {
                        "prompt": "A mountain landscape"
                    }
                }
                """;


        mockMvc.perform(
                        post("/api/ai/jobs")
                                .session(session)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )

                .andExpect(status().isForbidden());


        // The request must be rejected before reaching the service.
        verifyNoInteractions(aiJobService);
    }


    // ============================================================
    // 7. REJECT DELETE WITHOUT CSRF TOKEN
    // ============================================================

    @Test
    void shouldRejectCancellationWithoutCsrfToken() throws Exception {

        MockHttpSession session = authenticatedSession();

        UUID jobId = UUID.randomUUID();


        mockMvc.perform(
                        delete("/api/ai/jobs/{jobId}", jobId)
                                .session(session)
                )

                .andExpect(status().isForbidden());


        verifyNoInteractions(aiJobService);
    }


    // ============================================================
    // HELPER: CREATE QUEUED JOB
    // ============================================================

    private AiJob createQueuedJob() {

        return new AiJob(
                OWNER_ID,
                AiJobType.IMAGE_ANALYSIS,
                OBJECT_ID,
                "{}",
                3
        );
    }


    // ============================================================
    // HELPER: AUTHENTICATED SESSION
    // ============================================================

    /**
     * Creates a mock HTTP session containing an authenticated
     * StoreApp user.
     *
     * This follows the same principal structure used by
     * the existing StoreApp HTTP security tests.
     */
    private MockHttpSession authenticatedSession() {

        StoreAppUserPrincipal principal = new StoreAppUserPrincipal(
                OWNER_ID,
                "user@example.com",
                "password-hash",
                UserRole.USER,
                true
        );


        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        principal,
                        null,
                        principal.getAuthorities()
                );


        // Create a fresh security context for this session.
        SecurityContext securityContext =
                SecurityContextHolder.createEmptyContext();

        securityContext.setAuthentication(authentication);


        MockHttpSession session = new MockHttpSession();

        // Store the context under Spring Security's session key.
        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                securityContext
        );

        return session;
    }


    // ============================================================
    // HELPER: VALID XOR-MASKED CSRF TOKEN
    // ============================================================

    /**
     * Adds a valid XOR-masked CSRF token to an authenticated request.
     *
     * This matches Spring Security's default CSRF request handler.
     */
    private RequestPostProcessor withCsrf(MockHttpSession session) {

        return request -> {

            // Attach the authenticated session.
            request.setSession(session);

            // Generate the original CSRF token.
            DefaultCsrfToken csrfToken = new DefaultCsrfToken(
                    "X-CSRF-TOKEN",
                    "_csrf",
                    UUID.randomUUID().toString()
            );


            // Store the original token in the configured repository.
            csrfTokenRepository.saveToken(
                    csrfToken,
                    request,
                    new MockHttpServletResponse()
            );


            // Generate the masked representation expected by Spring Security.
            XorCsrfTokenRequestAttributeHandler handler =
                    new XorCsrfTokenRequestAttributeHandler();

            handler.handle(
                    request,
                    new MockHttpServletResponse(),
                    () -> csrfToken
            );


            // Retrieve the masked CsrfToken from the request attributes.
            CsrfToken maskedToken =
                    (CsrfToken) request.getAttribute("_csrf");


            // Submit the masked token through the expected header.
            request.addHeader(
                    csrfToken.getHeaderName(),
                    maskedToken.getToken()
            );

            return request;
        };
    }
}