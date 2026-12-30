package com.stranger.application.exception;

import java.util.UUID;

public class ObjectNotFoundException extends RuntimeException {

    public ObjectNotFoundException(UUID objectId) {
        super("Object not found: " + objectId);
    }}
