package com.stranger.application.authentication.dto;

/**
 * Generic response returned by the registration endpoint.
 *
 * The response deliberately does not disclose whether an email
 * address already has an associated account.
 */
public record RegistrationResponse(
        String message
) {
}