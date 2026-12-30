package com.stranger.application.ai.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Authenticated natural-language image-search request.
 *
 * Owner identity and published index versions are resolved
 * internally by StoreApp.
 */
public record ImageSearchRequest(

        @NotBlank(message = "Search query cannot be empty.")
        @Size(max = 8000, message = "Search query is too long.")
        String query,

        @Min(value = 1, message = "topK must be at least 1.")
        @Max(value = 100, message = "topK cannot exceed 100.")
        Integer topK

) {

    public int effectiveTopK() {
        return topK == null ? 10 : topK;
    }
}