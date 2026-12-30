package com.stranger.application.tinylink.domain;

import jakarta.persistence.*;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Represents a shortened public sharing link for a StoreApp object.
 *
 * Each link belongs to:
 *
 * - One stored object.
 * - One user who created the link.
 *
 * The short code is the unique identifier used when someone
 * accesses the shared object.
 *
 * A link can become unusable because:
 *
 * 1. Its owner revokes it.
 * 2. Its expiration time passes.
 */
@Entity
@Table(name = "shared_links")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SharedLink {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    // Object that this sharing link provides access to.
    @Column(name = "object_id", nullable = false, updatable = false)
    private UUID objectId;

    // User who created and manages this sharing link.
    @Column(name = "created_by", nullable = false, updatable = false)
    private UUID createdBy;

    // Unique Base62 code used in the shortened URL.
    @Column(name = "short_code", nullable = false, length = 32, updatable = false)
    private String shortCode;

    // Time when the sharing link was created.
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    // Null means that the link does not have a time-based expiration.
    @Column(name = "expires_at")
    private Instant expiresAt;

    // Null means that the owner has not revoked the link.
    @Column(name = "revoked_at")
    private Instant revokedAt;


    /**
     * Creates a new sharing link.
     *
     * The service creating this entity is responsible for
     * verifying object ownership and validating the short code.
     */
    public SharedLink(
            UUID objectId,
            UUID createdBy,
            String shortCode,
            Instant expiresAt
    ) {

        this.id = UUID.randomUUID();

        this.objectId = Objects.requireNonNull(objectId);

        this.createdBy = Objects.requireNonNull(createdBy);

        this.shortCode = Objects.requireNonNull(shortCode);

        this.expiresAt = expiresAt;
    }


    /**
     * Initialize creation metadata before PostgreSQL insertion.
     */
    @PrePersist
    protected void onCreate() {

        if (this.id == null) {
            this.id = UUID.randomUUID();
        }

        this.createdAt = Instant.now();
    }


    /**
     * Determines whether the link can currently be used.
     *
     * A link is usable when:
     *
     * 1. It has not been revoked.
     * 2. It has not expired.
     *
     * @param now current time
     * @return true when the link is usable
     */
    public boolean isUsableAt(Instant now) {

        return revokedAt == null
                && (
                expiresAt == null
                        || expiresAt.isAfter(now)
        );
    }


    /**
     * Revokes the sharing link.
     *
     * Revocation is idempotent: calling this method
     * multiple times does not change the original
     * revocation timestamp.
     */
    public void revoke() {

        if (this.revokedAt == null) {
            this.revokedAt = Instant.now();
        }
    }
}
