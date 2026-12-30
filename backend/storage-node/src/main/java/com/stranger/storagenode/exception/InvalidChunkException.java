package com.stranger.storagenode.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

// Indicates that a client supplied invalid chunk information.
@ResponseStatus(HttpStatus.BAD_REQUEST)
public class InvalidChunkException extends RuntimeException {

    public InvalidChunkException(String message) {
        super(message);
    }
}