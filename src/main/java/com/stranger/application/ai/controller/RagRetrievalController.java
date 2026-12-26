package com.stranger.application.ai.controller;

import com.stranger.application.ai.dto.request.RagRetrievalRequest;

import com.stranger.application.ai.rag.client.RagRetrievalResponse;

import com.stranger.application.ai.rag.service.RagRetrievalService;

import com.stranger.application.authentication.security.StoreAppUserPrincipal;

import jakarta.validation.Valid;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.web.server.ResponseStatusException;

/**
 * Authenticated API for retrieving indexed document chunks.
 *
 * StoreApp resolves the authenticated user's identity and
 * published indexing versions before contacting Python RAG.
 */
@RestController
@RequestMapping("/api/ai/rag")
@RequiredArgsConstructor
public class RagRetrievalController {

    private final RagRetrievalService retrievalService;

    /**
     * POST /api/ai/rag/retrieve
     */
    @PostMapping("/retrieve")
    public ResponseEntity<RagRetrievalResponse> retrieve(
            @Valid @RequestBody RagRetrievalRequest request,

            @AuthenticationPrincipal
            StoreAppUserPrincipal principal
    ) {

        // Authentication must be established by Spring Security.
        if (principal == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication is required."
            );
        }

        // Never accept the owner ID from the request body.
        RagRetrievalResponse response = retrievalService.retrieve(
                principal.userId(),
                request.query(),
                request.objectIds(),
                request.effectiveTopK(),
                request.sourceType()
        );

        return ResponseEntity.ok(response);
    }
}