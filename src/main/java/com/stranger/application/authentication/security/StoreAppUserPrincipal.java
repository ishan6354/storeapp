package com.stranger.application.authentication.security;

import com.stranger.application.authentication.domain.UserRole;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

// Represents a StoreApp user in Spring Security.
public record StoreAppUserPrincipal(
        UUID userId,
        String email,
        String passwordHash,
        UserRole role,
        boolean enabled
) implements UserDetails {

    // Convert the user's role into a Spring Security authority.
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {

        return List.of(
                new SimpleGrantedAuthority("ROLE_" + role.name())
        );
    }

    // Return the encoded password for authentication verification.
    @Override
    public String getPassword() {
        return passwordHash;
    }

    // Use the email address as the username.
    @Override
    public String getUsername() {
        return email;
    }

    // Spring Security checks whether this account is enabled.
    @Override
    public boolean isEnabled() {
        return enabled;
    }

    // These restrictions are not part of our current User entity.
    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }
}
