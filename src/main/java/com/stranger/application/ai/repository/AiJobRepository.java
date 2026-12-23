package com.stranger.application.ai.repository;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;


/**
 * Provides database operations for AI jobs.
 *
 * PostgreSQL is the source of truth for AI job information.
 *
 * This repository handles:
 *
 * 1. Finding jobs by ID.
 * 2. Finding jobs belonging to a particular user.
 * 3. Listing a user's job history.
 * 4. Retrieving jobs waiting for processing.
 * 5. Counting jobs by status.
 *
 * Actual AI processing is handled by separate workers.
 */
public interface AiJobRepository extends JpaRepository<AiJob, UUID> {


    // ============================================================
    // 1. FIND A JOB BELONGING TO A USER
    // ============================================================

    /**
     * Finds a job only when both its ID and owner ID match.
     *
     * This prevents one user from retrieving another user's
     * AI job simply by knowing its UUID.
     *
     * @param id AI job ID
     * @param ownerId authenticated user's ID
     * @return matching job, if accessible
     */
    Optional<AiJob> findByIdAndOwnerId(
            UUID id,
            UUID ownerId
    );


    // ============================================================
    // 2. LIST A USER'S JOBS
    // ============================================================

    /**
     * Retrieves a user's AI jobs, newest first.
     *
     * Pagination prevents loading an unlimited number
     * of historical jobs into memory.
     *
     * @param ownerId authenticated user's ID
     * @param pageable pagination information
     * @return paginated AI jobs
     */
    Page<AiJob> findAllByOwnerIdOrderByCreatedAtDesc(
            UUID ownerId,
            Pageable pageable
    );


    // ============================================================
    // 3. FIND THE NEXT QUEUED JOB
    // ============================================================

    /**
     * Retrieves the oldest job ready for processing.
     *
     * A job is eligible when:
     *
     * 1. Its status is QUEUED.
     * 2. Its availableAt timestamp has been reached.
     *
     * The single AI worker will retrieve and process these jobs.
     *
     * @param status expected job status
     * @param now current timestamp
     * @return next eligible job, if one exists
     */
    Optional<AiJob>
    findFirstByStatusAndAvailableAtLessThanEqualOrderByCreatedAtAsc(
            AiJobStatus status,
            Instant now
    );


    // ============================================================
    // 4. COUNT JOBS BY OWNER AND STATUS
    // ============================================================

    /**
     * Counts jobs belonging to a user with a particular status.
     *
     * Useful for dashboard statistics.
     *
     * @param ownerId user's ID
     * @param status job status
     * @return number of matching jobs
     */
    long countByOwnerIdAndStatus(
            UUID ownerId,
            AiJobStatus status
    );
}