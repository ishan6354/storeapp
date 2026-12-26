package com.stranger.application.ai.controller;

import com.stranger.application.ai.dto.request.RagRetrievalRequest;

import com.stranger.application.ai.rag.client.RagRetrievalResponse;

import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.ai.rag.service.RagRetrievalService;

import com.stranger.application.authentication.domain.UserRole;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


@ExtendWith(MockitoExtension.class)
class RagRetrievalControllerTest {

    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final UUID OBJECT_ID = UUID.randomUUID();

    @Mock
    private RagRetrievalService retrievalService;

    @InjectMocks
    private RagRetrievalController controller;

    private StoreAppUserPrincipal createPrincipal() {

        return new StoreAppUserPrincipal(
                OWNER_ID,
                "test@example.com",
                "unused-password-hash",
                UserRole.USER,
                true
        );
    }

    @Test
    void shouldUseAuthenticatedOwnerForRetrieval() {

        RagRetrievalRequest request = new RagRetrievalRequest(
                "Summarize my documents",
                List.of(OBJECT_ID),
                10,
                DocumentSourceType.DOCUMENT
        );

        RagRetrievalResponse expectedResponse =
                new RagRetrievalResponse(
                        List.of(),
                        false
                );

        when(retrievalService.retrieve(
                OWNER_ID,
                "Summarize my documents",
                List.of(OBJECT_ID),
                10,
                DocumentSourceType.DOCUMENT
        )).thenReturn(expectedResponse);

        ResponseEntity<RagRetrievalResponse> response =
                controller.retrieve(
                        request,
                        createPrincipal()
                );

        assertEquals(HttpStatus.OK, response.getStatusCode());

        assertSame(
                expectedResponse,
                response.getBody()
        );

        verify(retrievalService).retrieve(
                OWNER_ID,
                "Summarize my documents",
                List.of(OBJECT_ID),
                10,
                DocumentSourceType.DOCUMENT
        );
    }

    @Test
    void shouldUseDefaultTopKWhenNotProvided() {

        RagRetrievalRequest request = new RagRetrievalRequest(
                "Find my documents",
                null,
                null,
                null
        );

        RagRetrievalResponse expectedResponse =
                new RagRetrievalResponse(
                        List.of(),
                        false
                );

        when(retrievalService.retrieve(
                OWNER_ID,
                "Find my documents",
                null,
                5,
                null
        )).thenReturn(expectedResponse);

        ResponseEntity<RagRetrievalResponse> response =
                controller.retrieve(
                        request,
                        createPrincipal()
                );

        assertEquals(HttpStatus.OK, response.getStatusCode());

        verify(retrievalService).retrieve(
                OWNER_ID,
                "Find my documents",
                null,
                5,
                null
        );
    }

    @Test
    void shouldRejectMissingPrincipal() {

        RagRetrievalRequest request = new RagRetrievalRequest(
                "Find my documents",
                null,
                5,
                null
        );

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> controller.retrieve(request, null)
        );

        assertEquals(
                HttpStatus.UNAUTHORIZED,
                exception.getStatusCode()
        );

        verifyNoInteractions(retrievalService);
    }
}