package com.stranger.application.authentication.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class User {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "email", nullable = false, length = 320)
    private String email;

    // Stores the encoded password, never the original password.
    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 20)
    private UserRole role;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public User(String email, String passwordHash) {

        // Generate a unique identifier for this user.
        this.id = UUID.randomUUID();

        // Normalize the email so casing differences don't create
        // different application-level identities.
        this.email = email.trim().toLowerCase(Locale.ROOT);

        // The registration service must provide an encoded password.
        this.passwordHash = passwordHash;

        // Every newly registered account starts with the USER role.
        this.role = UserRole.USER;

        // Newly registered accounts are enabled by default.
        this.enabled = true;
    }

    @PrePersist
    protected void onCreate() {

        Instant now = Instant.now();

        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {

        this.updatedAt = Instant.now();
    }

    // Disable an account without deleting its data.
    public void disable() {
        this.enabled = false;
    }

    // Re-enable a previously disabled account.
    public void enable() {
        this.enabled = true;
    }
}
