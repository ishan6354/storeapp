package com.stranger.application.ai.repository;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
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

    /**
     * Counts a user's active AI jobs for the specified job types.
     *
     * Active jobs include QUEUED, RUNNING and CANCELLING.
     *
     * The caller supplies the public job types so automatic
     * internal image-processing jobs are not counted here.
     */
    @Query("""
        SELECT COUNT(job)
        FROM AiJob job
        WHERE job.ownerId = :ownerId
          AND job.jobType IN :jobTypes
          AND job.status IN :statuses
        """)
    long countActiveJobsByOwnerId(
            @Param("ownerId") UUID ownerId,
            @Param("jobTypes") List<AiJobType> jobTypes,
            @Param("statuses") List<AiJobStatus> statuses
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

    // ============================================================
// 7. RETRIEVE JOB WITH A DATABASE WRITE LOCK
// ============================================================

    /**
     * Retrieves and locks an AI job until the surrounding transaction
     * commits or rolls back.
     *
     * This serializes lease renewal and job-state transitions.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT job
        FROM AiJob job
        WHERE job.id = :jobId
        """)
    Optional<AiJob> findByIdForUpdate(
            @Param("jobId") UUID jobId
    );


// ============================================================
// 8. RETRIEVE USER-OWNED JOB WITH A DATABASE WRITE LOCK
// ============================================================

    /**
     * Retrieves and locks a job belonging to a particular user.
     *
     * Used when cancellation must invalidate an active worker's lease.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT job
        FROM AiJob job
        WHERE job.id = :jobId
          AND job.ownerId = :ownerId
        """)
    Optional<AiJob> findByIdAndOwnerIdForUpdate(
            @Param("jobId") UUID jobId,
            @Param("ownerId") UUID ownerId
    );

    // ============================================================
// 9. FIND EXPIRED RUNNING JOBS
// ============================================================

    /**
     * Retrieves abandoned AI jobs and locks their database rows.
     *
     * A job is eligible for recovery when:
     *
     * 1. Its status is RUNNING.
     * 2. Its lease has expired, or it has no lease.
     *
     * SKIP LOCKED allows multiple recovery instances to operate
     * concurrently without recovering the same job.
     *
     * Jobs with no lease are included for compatibility with
     * jobs created by the older markRunning() method.
     */
    @Query(
            value = """
                SELECT *
                FROM ai_jobs
                WHERE status = :status
                  AND (
                      lease_expires_at IS NULL
                      OR lease_expires_at <= :now
                  )
                ORDER BY
                    COALESCE(
                        lease_expires_at,
                        started_at,
                        created_at
                    ) ASC,
                    created_at ASC,
                    id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
                """,
            nativeQuery = true
    )
    List<AiJob> findExpiredRunningJobsForUpdate(
            @Param("status") String status,
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );
    // ============================================================
// FIND EXPIRED CANCELLING JOBS
// ============================================================

    /**
     * Retrieves CANCELLING jobs whose worker leases have expired.
     *
     * PostgreSQL row locks prevent multiple recovery coordinators
     * from recovering the same cancellation simultaneously.
     */
    @Query(
            value = """
            SELECT *
            FROM ai_jobs
            WHERE status = :status
              AND (
                  lease_expires_at IS NULL
                  OR lease_expires_at <= :now
              )
            ORDER BY
                COALESCE(
                    lease_expires_at,
                    started_at,
                    created_at
                ) ASC,
                created_at ASC,
                id ASC
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """,
            nativeQuery = true
    )
    List<AiJob> findExpiredCancellingJobsForUpdate(
            @Param("status") String status,
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );


    /**
     * Retrieves public AI job history while excluding internal
     * image-processing pipeline jobs.
     *
     * Pagination totals also exclude internal jobs.
     */
    Page<AiJob> findAllByOwnerIdAndJobTypeNotInOrderByCreatedAtDesc(
            UUID ownerId,
            List<AiJobType> excludedJobTypes,
            Pageable pageable
    );

    // ============================================================
    // FIND AI JOBS FOR OBJECT DELETION
    // ============================================================

    /**
     * Retrieves and locks every document- or image-indexing job
     * associated with an object.
     *
     * Deterministic ordering prevents inconsistent lock acquisition.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT job
        FROM AiJob job
        WHERE job.ownerId = :ownerId
          AND job.inputObjectId = :objectId
          AND job.jobType IN :jobTypes
        ORDER BY job.createdAt ASC, job.id ASC
        """)
    List<AiJob> findAllByOwnerIdAndInputObjectIdAndJobTypeInForUpdate(
            @Param("ownerId") UUID ownerId,
            @Param("objectId") UUID objectId,
            @Param("jobTypes") List<AiJobType> jobTypes
    );
}