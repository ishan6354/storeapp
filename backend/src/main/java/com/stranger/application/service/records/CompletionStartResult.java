package com.stranger.application.service.records;

import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadSession;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public record CompletionStartResult(
        UploadSession session,
        Optional<StoredObject> completedObject,
        Optional<UUID> completionToken
) {

    public CompletionStartResult {

        Objects.requireNonNull(session, "Upload session is required.");
        Objects.requireNonNull(
                completedObject,
                "Completed-object result must not be null."
        );
        Objects.requireNonNull(
                completionToken,
                "Completion-token result must not be null."
        );

        // Exactly one result must be present:
        // either the upload already completed or a new lease was acquired.
        if (completedObject.isPresent() == completionToken.isPresent()) {
            throw new IllegalArgumentException(
                    "Provide either a completed object or a completion token."
            );
        }
    }

    // Indicates whether this upload was already completed previously.
    public boolean alreadyCompleted() {
        return completedObject.isPresent();
    }
}