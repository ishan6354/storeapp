package com.stranger.application.authentication.service;

import com.stranger.application.authentication.domain.User;
import com.stranger.application.authentication.dto.RegistrationResponse;
import com.stranger.application.authentication.dto.LoginRequest;
import com.stranger.application.authentication.dto.RegisterRequest;
import com.stranger.application.authentication.repository.UserRepository;
import lombok.RequiredArgsConstructor;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class AuthenticationService {

    // BCrypt supports a maximum input of 72 bytes.
    private static final int MAX_PASSWORD_BYTES = 72;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final UserRegistrationWriter userRegistrationWriter;

    // Registers a new StoreApp user without revealing email existence.
    @Transactional
    public RegistrationResponse register(RegisterRequest request) {

        // Normalize the email to avoid casing inconsistencies.
        String email = normalizeEmail(request.email());

        // Check the actual UTF-8 byte length, not just character count.
        validateRegistrationPassword(request.password());

        /*
         * Calculate the BCrypt hash before checking whether the email
         * exists. This reduces the timing difference between the
         * existing-email and new-email paths.
         */
        String passwordHash = passwordEncoder.encode(request.password());

        // Use a generic response for both registration outcomes.
        if (userRepository.existsByEmailIgnoreCase(email)) {

            return new RegistrationResponse(
                    "If this email address was available, "
                            + "registration has been completed."
            );
        }

        // Create a user with the default USER role.
        User user = new User(email, passwordHash);

        /*
         * Insert the user in an independent transaction.
         *
         * Another coordinator might register the same email
         * after our initial existence check.
         */
        try {

            userRegistrationWriter.create(user);

        } catch (DataIntegrityViolationException exception) {

            /*
             * The independent transaction has already rolled back.
             *
             * Check whether another coordinator successfully registered
             * this email. If so, return the same generic response.
             *
             * Do not hide unrelated database constraint violations.
             */
            if (!userRepository.existsByEmailIgnoreCase(email)) {
                throw exception;
            }
        }

        // Never disclose whether the email already existed.
        return new RegistrationResponse(
                "If this email address was available, "
                        + "registration has been completed."
        );
    }

    // Verifies a user's email and password using Spring Security.
    @Transactional(readOnly = true)
    public Authentication authenticate(LoginRequest request) {

        String email = normalizeEmail(request.email());

        // Reject oversized passwords before passing them to BCrypt.
        if (request.password().getBytes(StandardCharsets.UTF_8).length
                > MAX_PASSWORD_BYTES) {

            throw new BadCredentialsException("Invalid email or password");
        }

        // Create an unauthenticated login request.
        UsernamePasswordAuthenticationToken authenticationRequest =
                UsernamePasswordAuthenticationToken.unauthenticated(
                        email,
                        request.password()
                );

        // Spring Security retrieves the user and verifies the password.
        return authenticationManager.authenticate(authenticationRequest);
    }

    // Normalize email addresses consistently across registration and login.
    private String normalizeEmail(String email) {

        return email.trim().toLowerCase(Locale.ROOT);
    }

    // Validate password length before storing a BCrypt hash.
    private void validateRegistrationPassword(String password) {

        int passwordBytes = password.getBytes(StandardCharsets.UTF_8).length;

        if (passwordBytes > MAX_PASSWORD_BYTES) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Password cannot exceed 72 UTF-8 bytes"
            );
        }
    }
}
