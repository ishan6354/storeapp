package com.stranger.application.ai.controller;

import com.stranger.application.ai.dto.response.ImageSearchResponse;
import com.stranger.application.ai.dto.response.ImageSearchResult;
import com.stranger.application.ai.rag.client.RagRetrievedChunk;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.service.RagRetrievalAdmissionService;
import com.stranger.application.ai.rag.service.RagRetrievalService;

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

import org.springframework.http.HttpStatus;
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
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.mockito.Mockito.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;


/**
 * Tests the actual authenticated HTTP behaviour of RagRetrievalController.
 *
 * Verifies:
 * 1. Authenticated retrieval.
 * 2. Authenticated owner propagation.
 * 3. Default topK handling.
 * 4. Authentication enforcement.
 * 5. CSRF protection.
 * 6. Request validation.
 */
@WebMvcTest(RagRetrievalController.class)
@Import({
        SecurityConfig.class,
        GlobalExceptionHandler.class,
        RagRetrievalControllerTest.TestSecurityConfiguration.class
})
class RagRetrievalControllerTest {

    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final UUID OBJECT_ID = UUID.randomUUID();

    private static final UUID POINT_ID = UUID.randomUUID();

    private static final UUID VERSION_ID = UUID.randomUUID();

    private static final String QUERY =
            "Summarize my documents";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CsrfTokenRepository csrfTokenRepository;

    @MockitoBean
    private RagRetrievalService retrievalService;
    @MockitoBean
    private com.stranger.application.ai.rag.service.ImageSearchService imageSearchService;

    @MockitoBean
    private RagRetrievalAdmissionService admissionService;

    // ============================================================
    // TEST SECURITY DEPENDENCIES
    // ============================================================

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
    // TEST FIXTURES
    // ============================================================

    @BeforeEach
    void configureAdmissionService() {

        // Execute the controller operation directly in ordinary HTTP tests.
        // Dedicated tests will simulate admission rejection.
        doAnswer(invocation -> {
            Supplier<?> operation = invocation.getArgument(1);
            return operation.get();
        }).when(admissionService).execute(
                any(UUID.class),
                any(Supplier.class)
        );
    }

    private RagRetrievalResponse createResponse() {

        RagRetrievedChunk chunk = new RagRetrievedChunk(
                POINT_ID,
                0.95,
                OWNER_ID,
                OBJECT_ID,
                VERSION_ID,
                1,
                "test-document-checksum",
                "document",
                "report.pdf",
                0,
                "Example retrieved document content.",
                List.of()
        );

        return new RagRetrievalResponse(
                List.of(chunk),
                true
        );
    }

    private String validRequestBody() {

        return """
                {
                    "query": "Summarize my documents",
                    "objectIds": [
                        "%s"
                    ],
                    "topK": 10,
                    "sourceType": "DOCUMENT"
                }
                """.formatted(OBJECT_ID);
    }

    private StoreAppUserPrincipal createPrincipal() {

        return new StoreAppUserPrincipal(
                OWNER_ID,
                "rag-test@example.com",
                "password-hash",
                UserRole.USER,
                true
        );
    }

    // ============================================================
    // TEST 1: AUTHENTICATED RETRIEVAL
    // ============================================================

    @Test
    void shouldRetrieveDocumentsSuccessfully() throws Exception {

        RagRetrievalResponse expectedResponse = createResponse();

        when(retrievalService.retrieve(
                OWNER_ID,
                QUERY,
                List.of(OBJECT_ID),
                10,
                DocumentSourceType.DOCUMENT
        )).thenReturn(expectedResponse);

        MockHttpSession session = authenticatedSession();

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validRequestBody())
                )

                .andExpect(status().isOk())

                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ))

                .andExpect(jsonPath("$.cacheHit")
                        .value(true))

                .andExpect(jsonPath("$.results.length()")
                        .value(1))

                .andExpect(jsonPath("$.results[0].id")
                        .value(POINT_ID.toString()))

                .andExpect(jsonPath("$.results[0].ownerId")
                        .value(OWNER_ID.toString()))

                .andExpect(jsonPath("$.results[0].objectId")
                        .value(OBJECT_ID.toString()))

                .andExpect(jsonPath("$.results[0].indexVersionId")
                        .value(VERSION_ID.toString()))

                .andExpect(jsonPath("$.results[0].attemptNumber")
                        .value(1))

                .andExpect(jsonPath("$.results[0].text")
                        .value("Example retrieved document content."));

        // The authenticated session's owner ID must be propagated.
        verify(retrievalService).retrieve(
                OWNER_ID,
                QUERY,
                List.of(OBJECT_ID),
                10,
                DocumentSourceType.DOCUMENT
        );
    }

    // ============================================================
    // TEST 2: DEFAULT TOP K
    // ============================================================

    @Test
    void shouldUseDefaultTopKWhenNotProvided() throws Exception {

        RagRetrievalResponse expectedResponse =
                new RagRetrievalResponse(
                        List.of(),
                        false
                );

        when(retrievalService.retrieve(
                OWNER_ID,
                QUERY,
                null,
                5,
                null
        )).thenReturn(expectedResponse);

        MockHttpSession session = authenticatedSession();

        String requestBody = """
                {
                    "query": "Summarize my documents"
                }
                """;

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )

                .andExpect(status().isOk())

                .andExpect(jsonPath("$.results.length()")
                        .value(0))

                .andExpect(jsonPath("$.cacheHit")
                        .value(false));

        verify(retrievalService).retrieve(
                OWNER_ID,
                QUERY,
                null,
                5,
                null
        );
    }

    // ============================================================
    // TEST 3: REJECT UNAUTHENTICATED REQUEST
    // ============================================================

    @Test
    void shouldRejectUnauthenticatedRetrieval() throws Exception {

        MockHttpSession session = new MockHttpSession();

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validRequestBody())
                )

                .andExpect(status().isUnauthorized());

        verifyNoInteractions(retrievalService);
    }

    // ============================================================
    // TEST 4: REJECT REQUEST WITHOUT CSRF
    // ============================================================

    @Test
    void shouldRejectRetrievalWithoutCsrfToken() throws Exception {

        MockHttpSession session = authenticatedSession();

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validRequestBody())
                )

                .andExpect(status().isForbidden());

        verifyNoInteractions(retrievalService);
    }

    // ============================================================
    // TEST 5: REJECT BLANK QUERY
    // ============================================================

    @Test
    void shouldRejectBlankQuery() throws Exception {

        MockHttpSession session = authenticatedSession();

        String requestBody = """
                {
                    "query": "   "
                }
                """;

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )

                .andExpect(status().isBadRequest());

        verifyNoInteractions(retrievalService);
    }

    // ============================================================
    // TEST 6: REJECT INVALID TOP K
    // ============================================================

    @Test
    void shouldRejectTopKAboveMaximum() throws Exception {

        MockHttpSession session = authenticatedSession();

        String requestBody = """
                {
                    "query": "Summarize my documents",
                    "topK": 101
                }
                """;

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )

                .andExpect(status().isBadRequest());

        verifyNoInteractions(retrievalService);
    }

    // ============================================================
    // TEST 7: REJECT TOO MANY SELECTED OBJECTS
    // ============================================================

    @Test
    void shouldRejectMoreThan500ObjectIds() throws Exception {

        MockHttpSession session = authenticatedSession();

        StringBuilder requestBody = new StringBuilder();

        requestBody.append("""
                {
                    "query": "Summarize my documents",
                    "objectIds": [
                """);

        for (int index = 0; index < 501; index++) {

            if (index > 0) {
                requestBody.append(",");
            }

            requestBody.append("\"")
                    .append(UUID.randomUUID())
                    .append("\"");
        }

        requestBody.append("""
                    ]
                }
                """);

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody.toString())
                )

                .andExpect(status().isBadRequest());

        verifyNoInteractions(retrievalService);
    }

    // ============================================================

    // ============================================================
    // IMAGE SEARCH API TESTS
    // ============================================================

    @Test
    void shouldSearchImagesForAuthenticatedOwner() throws Exception {

        UUID imageId = UUID.randomUUID();

        ImageSearchResponse expectedResponse =
                new ImageSearchResponse(
                        List.of(
                                new ImageSearchResult(
                                        imageId,
                                        "cat.png",
                                        "image/png",
                                        2048,
                                        0.97,
                                        "/api/objects/" + imageId
                                )
                        )
                );

        when(imageSearchService.search(
                OWNER_ID,
                "cats near windows",
                4
        )).thenReturn(expectedResponse);

        MockHttpSession session = authenticatedSession();

        String requestBody = """
                {
                    "query": "cats near windows",
                    "topK": 4
                }
                """;

        mockMvc.perform(
                        post("/api/ai/rag/images/search")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )

                .andExpect(status().isOk())

                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ))

                .andExpect(jsonPath("$.results.length()")
                        .value(1))

                .andExpect(jsonPath("$.results[0].objectId")
                        .value(imageId.toString()))

                .andExpect(jsonPath("$.results[0].originalFilename")
                        .value("cat.png"))

                .andExpect(jsonPath("$.results[0].contentType")
                        .value("image/png"))

                .andExpect(jsonPath("$.results[0].sizeBytes")
                        .value(2048))

                .andExpect(jsonPath("$.results[0].similarityScore")
                        .value(0.97))

                .andExpect(jsonPath("$.results[0].downloadUrl")
                        .value("/api/objects/" + imageId))

                // Internal indexing information must never be returned.
                .andExpect(jsonPath("$.results[0].text").doesNotExist())
                .andExpect(jsonPath("$.results[0].description").doesNotExist())
                .andExpect(jsonPath("$.results[0].indexVersionId").doesNotExist());

        verify(imageSearchService).search(
                OWNER_ID,
                "cats near windows",
                4
        );
    }


    @Test
    void shouldUseDefaultTopKForImageSearch() throws Exception {

        when(imageSearchService.search(
                OWNER_ID,
                "find cats",
                10
        )).thenReturn(new ImageSearchResponse(List.of()));

        MockHttpSession session = authenticatedSession();

        mockMvc.perform(
                        post("/api/ai/rag/images/search")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                            "query": "find cats"
                                        }
                                        """)
                )

                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(0));

        verify(imageSearchService).search(
                OWNER_ID,
                "find cats",
                10
        );
    }


    @Test
    void shouldRejectUnauthenticatedImageSearch() throws Exception {

        MockHttpSession session = new MockHttpSession();

        mockMvc.perform(
                        post("/api/ai/rag/images/search")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                            "query": "find cats"
                                        }
                                        """)
                )

                .andExpect(status().isUnauthorized());

        verifyNoInteractions(imageSearchService);
    }


    @Test
    void shouldRejectImageSearchWithoutCsrfToken() throws Exception {

        MockHttpSession session = authenticatedSession();

        mockMvc.perform(
                        post("/api/ai/rag/images/search")
                                .session(session)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                            "query": "find cats"
                                        }
                                        """)
                )

                .andExpect(status().isForbidden());

        verifyNoInteractions(imageSearchService);
    }


    @Test
    void shouldRejectBlankImageSearchQuery() throws Exception {

        MockHttpSession session = authenticatedSession();

        mockMvc.perform(
                        post("/api/ai/rag/images/search")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                            "query": "   "
                                        }
                                        """)
                )

                .andExpect(status().isBadRequest());

        verifyNoInteractions(imageSearchService);
    }


    @Test
    void shouldRejectImageSearchTopKAboveMaximum() throws Exception {

        MockHttpSession session = authenticatedSession();

        mockMvc.perform(
                        post("/api/ai/rag/images/search")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                            "query": "find cats",
                                            "topK": 101
                                        }
                                        """)
                )

                .andExpect(status().isBadRequest());

        verifyNoInteractions(imageSearchService);
    }


    // HELPER: AUTHENTICATED SESSION
    // ============================================================

    private MockHttpSession authenticatedSession() {

        StoreAppUserPrincipal principal = createPrincipal();

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        principal,
                        null,
                        principal.getAuthorities()
                );

        SecurityContext securityContext =
                SecurityContextHolder.createEmptyContext();

        securityContext.setAuthentication(authentication);

        MockHttpSession session = new MockHttpSession();

        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                securityContext
        );

        return session;
    }

    // ============================================================
    // HELPER: VALID XOR-MASKED CSRF TOKEN
    // ============================================================

    private RequestPostProcessor withCsrf(
            MockHttpSession session
    ) {

        return request -> {

            request.setSession(session);

            DefaultCsrfToken csrfToken = new DefaultCsrfToken(
                    "X-CSRF-TOKEN",
                    "_csrf",
                    UUID.randomUUID().toString()
            );

            csrfTokenRepository.saveToken(
                    csrfToken,
                    request,
                    new MockHttpServletResponse()
            );

            XorCsrfTokenRequestAttributeHandler handler =
                    new XorCsrfTokenRequestAttributeHandler();

            handler.handle(
                    request,
                    new MockHttpServletResponse(),
                    () -> csrfToken
            );

            CsrfToken maskedToken =
                    (CsrfToken) request.getAttribute("_csrf");

            request.addHeader(
                    csrfToken.getHeaderName(),
                    maskedToken.getToken()
            );

            return request;
        };
    }
    @Test
    void shouldRejectDocumentRetrievalWhenAdmissionIsFull()
            throws Exception {

        MockHttpSession session = authenticatedSession();

        doAnswer(invocation -> {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RAG retrieval capacity is full."
            );
        }).when(admissionService).execute(
                eq(OWNER_ID),
                any(Supplier.class)
        );

        mockMvc.perform(
                        post("/api/ai/rag/retrieve")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validRequestBody())
                )
                .andExpect(status().isTooManyRequests());

        verifyNoInteractions(retrievalService);
    }
    @Test
    void shouldRejectImageSearchWhenAdmissionIsFull()
            throws Exception {

        MockHttpSession session = authenticatedSession();

        doAnswer(invocation -> {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RAG retrieval capacity is full."
            );
        }).when(admissionService).execute(
                eq(OWNER_ID),
                any(Supplier.class)
        );

        String requestBody = """
            {
                "query": "cats near windows",
                "topK": 4
            }
            """;

        mockMvc.perform(
                        post("/api/ai/rag/images/search")
                                .session(session)
                                .with(withCsrf(session))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestBody)
                )
                .andExpect(status().isTooManyRequests());

        verifyNoInteractions(imageSearchService);
    }
}