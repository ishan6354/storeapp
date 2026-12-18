package com.stranger.application.exception;

public class ObjectStateConflictException extends RuntimeException {

    public ObjectStateConflictException(String message) {
        super(message);
    }
}
