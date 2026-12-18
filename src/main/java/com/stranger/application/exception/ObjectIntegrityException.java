package com.stranger.application.exception;

import java.util.UUID;

public class ObjectIntegrityException extends RuntimeException {

    public ObjectIntegrityException(UUID objectId) {

        super("Integrity verification failed for object: " + objectId);
    }
}
