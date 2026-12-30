package com.stranger.application.ai.dto.request;

import com.stranger.application.ai.rag.domain.DocumentSourceType;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * Request to retrieve relevant document chunks.
 *
 * Owner ID and indexing-version IDs are deliberately excluded.
 * Both are resolved internally by StoreApp.
 */
public record RagRetrievalRequest(

        @NotBlank(message = "Query cannot be empty.")
        @Size(max = 8000, message = "Query is too long.")
        String query,

        @Size(max = 500, message = "Too many objects selected.")
        List<@NotNull UUID> objectIds,

        @Min(value = 1, message = "topK must be at least 1.")
        @Max(value = 100, message = "topK cannot exceed 100.")
        Integer topK,

        DocumentSourceType sourceType

) {

    public int effectiveTopK() {
        return topK == null ? 5 : topK;
    }
}