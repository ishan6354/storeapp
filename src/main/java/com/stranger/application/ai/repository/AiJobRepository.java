package com.stranger.application.ai.repository;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;


/**
 * Provides database operations for AI jobs.
 *
 * PostgreSQL is the source of truth for AI job information.
 *
 * Supports:
 *
 * 1. Retrieving jobs belonging to users.
 * 2. Listing job history.
 * 3. Finding available jobs.
 * 4. Atomically claiming jobs for background workers.
 * 5. Counting jobs by owner and status.
 */
public interface AiJobRepository extends JpaRepository<AiJob, UUID> {


    // ============================================================
    // 1. FIND A JOB BELONGING TO A USER
    // ============================================================

    Optional<AiJob> findByIdAndOwnerId(
            UUID id,
            UUID ownerId
    );


    // ============================================================
    // 2. LIST A USER'S JOBS
    // ============================================================

    Page<AiJob> findAllByOwnerIdOrderByCreatedAtDesc(
            UUID ownerId,
            Pageable pageable
    );


    // ============================================================
    // 3. FIND THE NEXT QUEUED JOB
    // ============================================================

    Optional<AiJob>
    findFirstByStatusAndAvailableAtLessThanEqualOrderByCreatedAtAsc(
            AiJobStatus status,
            Instant now
    );


    // ============================================================
    // 4. COUNT JOBS BY OWNER AND STATUS
    // ============================================================

    long countByOwnerIdAndStatus(
            UUID ownerId,
            AiJobStatus status
    );


    // ============================================================
    // 5. FIND NEXT QUEUED JOB BY TYPE
    // ============================================================

    /**
     * Retrieves the oldest available job of a particular type.
     *
     * This method is useful for inspecting the queue.
     */
    Optional<AiJob>
    findFirstByJobTypeAndStatusAndAvailableAtLessThanEqualOrderByCreatedAtAsc(
            AiJobType jobType,
            AiJobStatus status,
            Instant now
    );


    // ============================================================
    // 6. ATOMICALLY CLAIM THE NEXT AVAILABLE JOB
    // ============================================================

    /**
     * Retrieves and locks one available job.
     *
     * PostgreSQL's SKIP LOCKED ensures that another worker
     * does not wait for or retrieve a job already claimed
     * by another worker.
     *
     * The lock remains active until the surrounding
     * service transaction commits.
     *
     * Jobs that have exhausted their retry attempts are excluded.
     */
    @Query(
            value = """
                    SELECT *
                    FROM ai_jobs
                    WHERE job_type = :jobType
                      AND status = :status
                      AND available_at <= :now
                      AND attempt_count < max_attempts
                    ORDER BY created_at ASC
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """,
            nativeQuery = true
    )
    Optional<AiJob> claimNextAvailableJob(
            @Param("jobType") String jobType,
            @Param("status") String status,
            @Param("now") Instant now
    );
}