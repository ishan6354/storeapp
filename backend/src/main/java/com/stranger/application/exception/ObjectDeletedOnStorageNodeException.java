package com.stranger.application.exception;

import java.util.UUID;

public class ObjectDeletedOnStorageNodeException extends RuntimeException {

    public ObjectDeletedOnStorageNodeException(
            String nodeId,
            UUID objectId
    ) {
        super(
                "Object " + objectId
                        + " has been tombstoned on storage node "
                        + nodeId
        );
    }
}