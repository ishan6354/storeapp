package com.stranger.application.authentication.controller;

import com.stranger.application.authentication.dto.AuthResponse;
import com.stranger.application.authentication.dto.LoginRequest;
import com.stranger.application.authentication.dto.RegisterRequest;
import com.stranger.application.authentication.dto.RegistrationResponse;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.authentication.service.AuthenticationService;
import com.stranger.application.authentication.service.AuthRateLimitService;
import com.stranger.application.exception.AuthenticationRateLimitExceededException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthenticationService authenticationService;

    private final AuthRateLimitService authRateLimitService;

    private final SecurityContextRepository securityContextRepository;

    private final SessionAuthenticationStrategy sessionAuthenticationStrategy;


    // Returns information about the currently authenticated user.
    @GetMapping("/me")
    public AuthResponse currentUser(
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) {

        // Spring Security obtains this principal from the existing HTTP session.
        return new AuthResponse(
                principal.userId(),
                principal.email()
        );
    }



    // Provides the frontend with the CSRF token required for protected requests.
    @GetMapping("/csrf")
    public CsrfToken csrf(CsrfToken csrfToken) {

        // Spring Security generates the token when it is first requested.
        return csrfToken;
    }

    // Registers a new user.
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.OK)
    public RegistrationResponse register(
            @Valid @RequestBody RegisterRequest request,
            HttpServletRequest httpRequest
    ) {

        // Check registration limits before performing database operations.
        long retryAfterSeconds = authRateLimitService.checkRegistration(
                httpRequest,
                request.email()
        );

        if (retryAfterSeconds > 0) {
            throw new AuthenticationRateLimitExceededException(
                    retryAfterSeconds
            );
        }

        // Registration creates the account but does not automatically log in.
        // The response deliberately does not disclose email existence.
        return authenticationService.register(request);
    }

    // Authenticates a user and creates a server-side session.
    @PostMapping("/login")
    public AuthResponse login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse
    ) {

        // Check login limits before invoking BCrypt authentication.
        long retryAfterSeconds = authRateLimitService.checkLogin(
                httpRequest,
                request.email()
        );

        if (retryAfterSeconds > 0) {
            throw new AuthenticationRateLimitExceededException(
                    retryAfterSeconds
            );
        }

        Authentication authentication;

        try {

            // Verify the email and password using Spring Security.
            authentication = authenticationService.authenticate(request);

        } catch (AuthenticationException exception) {

            // Return the same error for unknown users and incorrect passwords.
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Invalid email or password"
            );
        }

        // Rotate the session ID before associating it with the authenticated user.
        sessionAuthenticationStrategy.onAuthentication(
                authentication,
                httpRequest,
                httpResponse
        );

        // Create a fresh security context for this authenticated user.
        SecurityContext securityContext =
                SecurityContextHolder.createEmptyContext();

        // Attach the authenticated user to the context.
        securityContext.setAuthentication(authentication);

        // Make the context available during the current request.
        SecurityContextHolder.setContext(securityContext);

        // Persist the context in the HTTP session.
        // Spring Session stores this session in Redis.
        securityContextRepository.saveContext(
                securityContext,
                httpRequest,
                httpResponse
        );

        // Extract public user information from the authenticated principal.
        StoreAppUserPrincipal principal =
                (StoreAppUserPrincipal) authentication.getPrincipal();

        // Never return the password or password hash.
        return new AuthResponse(
                principal.userId(),
                principal.email()
        );
    }
}