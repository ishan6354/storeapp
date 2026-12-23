package com.stranger.application.tinylink.service;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;

import com.stranger.application.exception.SharedLinkNotFoundException;
import com.stranger.application.repository.StoredObjectRepository;

import com.stranger.application.tinylink.cache.SharedLinkCacheEntry;
import com.stranger.application.tinylink.cache.SharedLinkCacheService;
import com.stranger.application.tinylink.domain.SharedLink;
import com.stranger.application.tinylink.repository.SharedLinkRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Handles the creation and management of TinyLink sharing links.
 *
 * A sharing link connects a short code to an existing StoreApp object.
 *
 * IMPORTANT RESPONSIBILITIES:
 *
 * 1. Verify that the requesting user owns the object.
 * 2. Ensure that the object is ACTIVE.
 * 3. Validate the requested expiration time.
 * 4. Generate a unique short code.
 * 5. Persist the sharing link in PostgreSQL.
 *
 * The service does not handle actual object downloads.
 * Existing StoreApp download services will handle that separately.
 */
@Service
@RequiredArgsConstructor
public class SharedLinkService {

    /*
     * Provides access to the existing StoreApp object metadata.
     *
     * We reuse this repository rather than creating another
     * object repository inside TinyLink.
     */
    private final StoredObjectRepository objectRepository;

    /*
     * Saves and retrieves TinyLink sharing-link records.
     */
    private final SharedLinkRepository sharedLinkRepository;

    /*
     * Generates random Base62 codes.
     */
    private final ShortCodeGeneratorService shortCodeGeneratorService;


    /*
     * Maximum number of code-generation attempts.
     *
     * Collisions should be extremely uncommon with 10-character
     * Base62 codes, but we still handle them explicitly.
     */
    private static final int MAX_CODE_GENERATION_ATTEMPTS = 5;


    private final SharedLinkCacheService sharedLinkCacheService;


    /**
     * Creates a sharing link for an object owned by the requesting user.
     *
     * The object must exist, belong to the requesting user
     * and have ACTIVE status.
     *
     * @param objectId ID of the object being shared
     * @param ownerId ID of the authenticated user
     * @param expiresAt optional expiration timestamp
     * @return persisted sharing-link entity
     */
    public SharedLink createLink(
            UUID objectId,
            UUID ownerId,
            Instant expiresAt
    ) {

        // Validate the identifiers supplied by the caller.
        if (objectId == null || ownerId == null) {

            throw new InvalidRequestException(
                    "Object ID and owner ID are required."
            );
        }


        // Capture the current time once for expiration validation.
        Instant now = Instant.now();


        // A link cannot expire in the past or at the current instant.
        if (expiresAt != null && !expiresAt.isAfter(now)) {

            throw new InvalidRequestException(
                    "Link expiration must be in the future."
            );
        }


        /*
         * STEP 1: VERIFY OBJECT OWNERSHIP AND STATUS.
         *
         * This query only returns an object when:
         *
         * - Its ID matches objectId.
         * - Its owner matches ownerId.
         * - Its status is ACTIVE.
         *
         * We deliberately return the same not-found exception
         * for inaccessible objects to avoid exposing whether
         * another user's object exists.
         */
        objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        ).orElseThrow(() ->
                new ObjectNotFoundException(objectId)
        );


        /*
         * STEP 2: GENERATE AND PERSIST A UNIQUE SHORT CODE.
         *
         * A code can collide with an existing database record.
         *
         * We therefore generate another candidate when a collision
         * is detected.
         */
        for (int attempt = 1;
             attempt <= MAX_CODE_GENERATION_ATTEMPTS;
             attempt++) {

            // Generate a new random Base62 code.
            String shortCode = shortCodeGeneratorService.generate();


            /*
             * Check whether this code has already been assigned.
             *
             * This preliminary check avoids unnecessary insert attempts.
             *
             * PostgreSQL's UNIQUE constraint remains the final
             * protection against concurrent duplicate inserts.
             */
            if (sharedLinkRepository.findByShortCode(shortCode).isPresent()) {

                continue;
            }


            // Create the new sharing-link entity.
            SharedLink sharedLink = new SharedLink(
                    objectId,
                    ownerId,
                    shortCode,
                    expiresAt
            );


            try {

                /*
                 * STEP 3: SAVE THE SHARING LINK.
                 *
                 * saveAndFlush() sends the INSERT to PostgreSQL
                 * immediately so constraint violations can be detected.
                 */
                return sharedLinkRepository.saveAndFlush(sharedLink);

            } catch (DataIntegrityViolationException exception) {

                /*
                 * Another coordinator might have generated and inserted
                 * the same code between our preliminary check and INSERT.
                 *
                 * Because this service does not wrap the entire method
                 * in one transaction, the failed repository transaction
                 * has already rolled back before we perform this lookup.
                 *
                 * Retry only when the conflicting code now exists.
                 *
                 * Other database integrity violations must propagate.
                 */
                if (sharedLinkRepository.findByShortCode(shortCode).isEmpty()) {

                    throw exception;
                }
            }
        }


        /*
         * Five consecutive collisions are extraordinarily unlikely.
         *
         * Do not generate an invalid link or silently return an empty result.
         * Report the failure so the client can retry.
         */
        throw new ObjectStateConflictException(
                "Unable to generate a unique sharing link. Please retry."
        );
    }

    // ============================================================
    // 2. LIST SHARING LINKS
    // ============================================================

    /**
     * Retrieves all sharing links created by the owner for an object.
     *
     * HTTP endpoint will be:
     *
     * GET /api/objects/{objectId}/share-links
     *
     * PROCESS:
     *
     * 1. Verify that the object exists, belongs to the requesting
     *    user and is ACTIVE.
     * 2. Retrieve all sharing links created by that user for
     *    that object.
     * 3. Return the links ordered by creation time, newest first.
     *
     * Expired and revoked links are included because the owner
     * may still need to inspect or manage them.
     *
     * @param objectId ID of the object
     * @param ownerId ID of the authenticated user
     * @return sharing links belonging to the owner for this object
     */
    public List<SharedLink> listLinks(
            UUID objectId,
            UUID ownerId
    ) {

        // Validate the identifiers supplied by the caller.
        if (objectId == null || ownerId == null) {

            throw new InvalidRequestException(
                    "Object ID and owner ID are required."
            );
        }

        /*
         * Verify object ownership and status.
         *
         * This prevents a user from listing sharing links
         * belonging to another user's object.
         */
        objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        ).orElseThrow(() ->
                new ObjectNotFoundException(objectId)
        );

        /*
         * Retrieve the sharing links created by this owner
         * for this particular object.
         *
         * The repository orders them by creation time,
         * newest first.
         */
        return sharedLinkRepository
                .findAllByObjectIdAndCreatedByOrderByCreatedAtDesc(
                        objectId,
                        ownerId
                );
    }

    // ============================================================
    // 3. REVOKE SHARING LINK
    // ============================================================

    /**
     * Revokes a sharing link using its ID and owner ID.
     *
     * This method is retained for compatibility with existing callers.
     */
    public void revokeLink(
            UUID linkId,
            UUID ownerId
    ) {

        if (linkId == null || ownerId == null) {
            throw new InvalidRequestException(
                    "Link ID and owner ID are required."
            );
        }

        SharedLink sharedLink = sharedLinkRepository
                .findByIdAndCreatedBy(linkId, ownerId)
                .orElseThrow(SharedLinkNotFoundException::new);

        revokeAndEvict(sharedLink);
    }


    /**
     * Revokes a sharing link belonging to a particular object.
     *
     * Verifies:
     * 1. Link ID.
     * 2. Object ID.
     * 3. Authenticated owner's ID.
     *
     * This prevents a link belonging to another object or user
     * from being revoked through a different URL.
     */
    public void revokeLink(
            UUID objectId,
            UUID linkId,
            UUID ownerId
    ) {

        if (objectId == null || linkId == null || ownerId == null) {
            throw new InvalidRequestException(
                    "Object ID, link ID and owner ID are required."
            );
        }

        SharedLink sharedLink = sharedLinkRepository
                .findByIdAndObjectIdAndCreatedBy(
                        linkId,
                        objectId,
                        ownerId
                )
                .orElseThrow(SharedLinkNotFoundException::new);

        revokeAndEvict(sharedLink);
    }


    /**
     * Performs the actual revocation.
     *
     * The entity preserves the original revokedAt timestamp
     * when a link is revoked more than once.
     */
    private void revokeAndEvict(SharedLink sharedLink) {

        // Mark the link as revoked.
        sharedLink.revoke();

        // Save the updated state in PostgreSQL.
        sharedLinkRepository.save(sharedLink);

        // Remove the cached mapping from Redis.
        sharedLinkCacheService.evict(
                sharedLink.getShortCode()
        );
    }

    // ============================================================
    // 4. RESOLVE PUBLIC SHARING LINK
    // ============================================================


    /**
     * Resolves a public sharing code into its associated object ID.
     *
     * Resolution uses Redis first and PostgreSQL as the source of truth.
     *
     * PROCESS:
     *
     * 1. Check Redis for the short code.
     * 2. If found, validate its expiration.
     * 3. If missing, retrieve the sharing link from PostgreSQL.
     * 4. Validate revocation and expiration.
     * 5. Cache valid links.
     * 6. Return the associated object ID.
     *
     * @param shortCode public sharing code
     * @return ID of the object being shared
     */
    public UUID getUsableObjectId(String shortCode) {

        // Reject missing or blank short codes.
        if (shortCode == null || shortCode.isBlank()) {

            throw new SharedLinkNotFoundException();
        }

        // Capture the current time once for consistent validation.
        Instant now = Instant.now();

        /*
         * STEP 1: CHECK REDIS.
         *
         * Redis returns an Optional:
         *
         * Present = cache hit.
         * Empty = cache miss or Redis unavailable.
         */
        var cachedEntry = sharedLinkCacheService.get(shortCode);

        if (cachedEntry.isPresent()) {

            SharedLinkCacheEntry entry = cachedEntry.get();

            // A cached link must never outlive its expiration time.
            if (!entry.isUsableAt(now)) {

                // Remove the expired entry.
                sharedLinkCacheService.evict(shortCode);

                throw new SharedLinkNotFoundException();
            }

            // Cache hit: no PostgreSQL lookup is necessary.
            return entry.objectId();
        }

        /*
         * STEP 2: CACHE MISS.
         *
         * Query PostgreSQL because it is the source of truth.
         */
        SharedLink sharedLink = sharedLinkRepository
                .findByShortCode(shortCode)
                .orElseThrow(SharedLinkNotFoundException::new);

        /*
         * STEP 3: VALIDATE THE DATABASE RECORD.
         *
         * This checks:
         *
         * - revokedAt must be null.
         * - expiresAt must be null or in the future.
         */
        if (!sharedLink.isUsableAt(now)) {

            // Do not retain an unusable entry in Redis.
            sharedLinkCacheService.evict(shortCode);

            throw new SharedLinkNotFoundException();
        }

        /*
         * STEP 4: POPULATE REDIS.
         *
         * Cache only the information required for public resolution.
         */
        sharedLinkCacheService.put(
                shortCode,
                new SharedLinkCacheEntry(
                        sharedLink.getObjectId(),
                        sharedLink.getExpiresAt()
                )
        );

        // Return the object ID to the download controller.
        return sharedLink.getObjectId();
    }
}