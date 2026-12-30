package com.stranger.application.tinylink.repository;





import com.stranger.application.tinylink.domain.SharedLink;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Provides database operations for shortened sharing links.
 */
public interface SharedLinkRepository
        extends JpaRepository<SharedLink, UUID> {

    // Resolve a short code into its associated sharing-link record.
    Optional<SharedLink> findByShortCode(String shortCode);

    // Find a link only when it belongs to the requesting user.
    Optional<SharedLink> findByIdAndCreatedBy(
            UUID id,
            UUID createdBy
    );

    // Retrieve all links created by a particular user for an object.
    List<SharedLink> findAllByObjectIdAndCreatedByOrderByCreatedAtDesc(
            UUID objectId,
            UUID createdBy
    );

    Optional<SharedLink> findByIdAndObjectIdAndCreatedBy(
            UUID id,
            UUID objectId,
            UUID createdBy
    );
}
