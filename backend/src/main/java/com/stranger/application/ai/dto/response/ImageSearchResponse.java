package com.stranger.application.ai.dto.response;

import java.util.List;

/**
 * Public response containing matching original images.
 */
public record ImageSearchResponse(
        List<ImageSearchResult> results
) {

    public ImageSearchResponse {
        results = results == null
                ? List.of()
                : List.copyOf(results);
    }
}