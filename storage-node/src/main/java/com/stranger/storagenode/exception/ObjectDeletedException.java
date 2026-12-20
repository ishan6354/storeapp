package com.stranger.storagenode.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.util.UUID;

@ResponseStatus(HttpStatus.GONE)
public class ObjectDeletedException extends RuntimeException {

    public ObjectDeletedException(UUID objectId) {
        super(
                "Object " + objectId
                        + " has been deleted and cannot accept new chunks."
        );
    }
}