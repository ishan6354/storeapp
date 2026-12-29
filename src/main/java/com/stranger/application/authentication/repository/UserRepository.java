package com.stranger.application.authentication.repository;

import com.stranger.application.authentication.domain.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID> {

    // Find an account using its email address.
    // Ignore case so email lookup remains case-insensitive.
    @Transactional(readOnly = true)
    Optional<User> findByEmailIgnoreCase(String email);

    // Check whether an email address is already registered.
    @Transactional(readOnly = true)
    boolean existsByEmailIgnoreCase(String email);
}
