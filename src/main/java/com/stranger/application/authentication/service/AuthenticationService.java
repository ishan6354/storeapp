package com.stranger.application.authentication.service;

import com.stranger.application.authentication.domain.User;
import com.stranger.application.authentication.dto.AuthResponse;
import com.stranger.application.authentication.dto.LoginRequest;
import com.stranger.application.authentication.dto.RegisterRequest;
import com.stranger.application.authentication.repository.UserRepository;
import lombok.RequiredArgsConstructor;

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

    // Registers a new StoreApp user.
    @Transactional
    public AuthResponse register(RegisterRequest request) {

        // Normalize the email to avoid casing inconsistencies.
        String email = normalizeEmail(request.email());

        // Check the actual UTF-8 byte length, not just character count.
        validateRegistrationPassword(request.password());

        // Prevent registration using an existing email address.
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Email address is already registered"
            );
        }

        // Hash the password before it is stored in PostgreSQL.
        String passwordHash = passwordEncoder.encode(request.password());

        // Create a user with the default USER role.
        User user = new User(email, passwordHash);

        // Persist the new user.
        User savedUser = userRepository.saveAndFlush(user);

        // Return only public user information.
        // Never expose the password hash.
        return new AuthResponse(
                savedUser.getId(),
                savedUser.getEmail()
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
