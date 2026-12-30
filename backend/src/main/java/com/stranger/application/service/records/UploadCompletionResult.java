package com.stranger.application.service.records;

import com.stranger.application.domain.StoredObject;

public record UploadCompletionResult(
        StoredObject object,
        boolean newlyCompleted
) {
}
