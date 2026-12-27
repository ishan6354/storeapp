package com.stranger.application.exception;

import java.io.IOException;
import java.util.UUID;

/**
 * Indicates that distributed deletion has started but could not
 * finish because one or more storage nodes failed.
 *
 * The object remains in the DELETING state.
 * The scheduled recovery worker will retry the operation.
 */
public class ObjectDeletionPendingException extends IOException {

    public ObjectDeletionPendingException(
            UUID objectId,
            IOException cause
    ) {
        super(
                "Deletion of object " + objectId
                        + " is pending. The recovery worker will retry it.",
                cause
        );
    }

    /**
     * Indicates that deletion must wait for another cleanup operation.
     *
     * @param objectId ID of the object whose deletion is pending
     * @param reason explains why deletion must be retried
     */
    public ObjectDeletionPendingException(
            UUID objectId,
            String reason
    ) {
        super(
                "Deletion of object " + objectId
                        + " is pending because " + reason
                        + ". The recovery worker will retry it."
        );
    }
}