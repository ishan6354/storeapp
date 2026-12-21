package com.stranger.application.authentication.dto;

import java.util.UUID;

// Contains the user's basic information after successful authentication.
public record AuthResponse(
        UUID userId,
        String email
) {
}