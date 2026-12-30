package com.stranger.application.exception;

/**
 * Indicates that an authentication endpoint exceeded its
 * configured request rate limit.
 *
 * The retry duration is returned through the HTTP Retry-After header.
 */
public final class AuthenticationRateLimitExceededException
        extends RuntimeException {

    private final long retryAfterSeconds;

    public AuthenticationRateLimitExceededException(
            long retryAfterSeconds
    ) {

        super(
                "Too many authentication requests. "
                        + "Please try again later."
        );

        if (retryAfterSeconds < 1) {
            throw new IllegalArgumentException(
                    "Retry duration must be at least one second."
            );
        }

        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}