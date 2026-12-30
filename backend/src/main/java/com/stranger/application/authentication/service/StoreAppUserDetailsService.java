package com.stranger.application.authentication.service;

import com.stranger.application.authentication.domain.User;
import com.stranger.application.authentication.repository.UserRepository;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.Locale;

// Loads StoreApp users for Spring Security authentication.
@Service
@RequiredArgsConstructor
public class StoreAppUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;

    // Spring Security calls this method when authenticating a username.
    @Override
    public UserDetails loadUserByUsername(String email)
            throws UsernameNotFoundException {

        // Normalize the email before searching the database.
        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);

        // Retrieve the user from PostgreSQL.
        User user = userRepository.findByEmailIgnoreCase(normalizedEmail)
                .orElseThrow(() ->
                        new UsernameNotFoundException("Invalid email or password")
                );

        // Convert the database entity into Spring Security's user representation.
        return new StoreAppUserPrincipal(
                user.getId(),
                user.getEmail(),
                user.getPasswordHash(),
                user.getRole(),
                user.isEnabled()
        );
    }
}