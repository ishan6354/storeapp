package com.stranger.application.exception;

/**
 * Indicates that a completion worker no longer owns the upload lease.
 *
 * A worker must not renew, finalize, or reset an upload after losing
 * ownership of its completion lease.
 */
public class UploadCompletionLeaseLostException extends RuntimeException {

    public UploadCompletionLeaseLostException(String message) {
        super(message);
    }

    public UploadCompletionLeaseLostException(
            String message,
            Throwable cause
    ) {
        super(message, cause);
    }
}