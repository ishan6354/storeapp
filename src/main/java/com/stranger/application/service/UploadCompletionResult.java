package com.stranger.application.service;

import com.stranger.application.domain.StoredObject;

public record UploadCompletionResult(
        StoredObject object,
        boolean newlyCompleted
) {
}
