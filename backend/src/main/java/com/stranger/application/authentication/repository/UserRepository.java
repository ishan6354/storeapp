package com.stranger.application.authentication.repository;

import com.stranger.application.authentication.domain.User;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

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

    /**
     * Retrieves and exclusively locks a user row.
     *
     * The lock remains active until the surrounding transaction
     * commits or rolls back.
     *
     * This allows multiple coordinators to serialize AI job
     * admission checks for the same user.
     */
    @Transactional
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT appUser
        FROM User appUser
        WHERE appUser.id = :userId
        """)
    Optional<User> findByIdForUpdate(
            @Param("userId") UUID userId
    );
}
