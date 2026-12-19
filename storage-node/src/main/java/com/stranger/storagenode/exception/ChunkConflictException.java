package com.stranger.storagenode.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

// Indicates that a chunk already exists with different contents.
@ResponseStatus(HttpStatus.CONFLICT)
public class ChunkConflictException extends RuntimeException {

    public ChunkConflictException(String message) {
        super(message);
    }
}
