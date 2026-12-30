package com.stranger.storagenode.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.util.UUID;

@ResponseStatus(HttpStatus.NOT_FOUND)
public class ChunkNotFoundException extends RuntimeException {

    public ChunkNotFoundException(UUID objectId, int chunkNumber) {
        super(
                "Chunk " + chunkNumber
                        + " for object " + objectId
                        + " was not found."
        );
    }
}