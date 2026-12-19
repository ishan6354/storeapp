package com.stranger.application.exception;

import java.util.UUID;

// Indicates that the object cannot currently be retrieved
// from the available storage-node replicas.
public class ObjectUnavailableException extends RuntimeException {

    public ObjectUnavailableException(UUID objectId, String reason) {
        super(
                "Object " + objectId
                        + " is currently unavailable. "
                        + reason
        );
    }
}
