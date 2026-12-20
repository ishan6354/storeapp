package com.stranger.application.exception;

import java.io.IOException;
import java.util.UUID;

public class ChunkMissingOnNodeException extends IOException {

    public ChunkMissingOnNodeException(
            String nodeId,
            UUID objectId,
            int chunkNumber
    ) {
        super(
                "Chunk " + chunkNumber
                        + " for object " + objectId
                        + " is missing on storage node " + nodeId
        );
    }
}
