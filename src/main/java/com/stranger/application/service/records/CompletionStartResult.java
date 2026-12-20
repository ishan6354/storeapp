package com.stranger.application.service.records;



import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadSession;

import java.util.Optional;

public record CompletionStartResult(
        UploadSession session,
        Optional<StoredObject> completedObject
) {

    // Indicates whether this upload was already completed previously.
    public boolean alreadyCompleted() {
        return completedObject.isPresent();
    }
}
