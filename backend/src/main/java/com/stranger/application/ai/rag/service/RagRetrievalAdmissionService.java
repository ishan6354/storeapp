package com.stranger.application.ai.rag.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import java.util.concurrent.ScheduledFuture;

import java.util.function.Supplier;


/**
 * Distributed concurrency admission control for synchronous RAG requests.
 *
 * Both document retrieval and image search share the same limits.
 *
 * Redis is shared by StoreApp coordinators, so the limits apply
 * across every running coordinator.
 *
 * Each admitted request owns a renewable lease.
 */
@Service
public class RagRetrievalAdmissionService {

    private static final Logger log =
            LoggerFactory.getLogger(RagRetrievalAdmissionService.class);

    /*
     * One Redis key stores every active RAG request.
     *
     * The hash tag allows this key to remain Redis Cluster compatible.
     */
    private static final String LEASES_KEY =
            "storeapp:rag-admission:v1:{rag-admission}:leases";


    // ============================================================
    // 1. ATOMIC ADMISSION SCRIPT
    // ============================================================

    /*
     * Responsibilities:
     *
     * 1. Obtain time from Redis rather than coordinator clocks.
     * 2. Remove expired leases.
     * 3. Count active global leases.
     * 4. Count active leases belonging to the requested user.
     * 5. Enforce both limits.
     * 6. Register the new lease atomically.
     */
    private static final String ACQUIRE_LUA = """

            local redisTime = redis.call('TIME')

            local nowMs =
                tonumber(redisTime[1]) * 1000
                + math.floor(tonumber(redisTime[2]) / 1000)

            local leaseMs = tonumber(ARGV[1])
            local perUserLimit = tonumber(ARGV[2])
            local globalLimit = tonumber(ARGV[3])

            local ownerId = ARGV[4]
            local token = ARGV[5]

            if not leaseMs or not perUserLimit or not globalLimit
                or leaseMs < 1
                or perUserLimit < 1
                or globalLimit < 1 then

                return redis.error_reply('Invalid RAG admission configuration')
            end

            if not ownerId or ownerId == ''
                or not token or token == '' then

                return redis.error_reply('Missing RAG admission identity')
            end

            -- Remove all leases whose expiration time has passed.
            local expired = redis.call(
                'ZRANGEBYSCORE',
                KEYS[1],
                '-inf',
                nowMs
            )

            for _, member in ipairs(expired) do
                redis.call('ZREM', KEYS[1], member)
            end

            -- Read the remaining active leases.
            local members = redis.call(
                'ZRANGE',
                KEYS[1],
                0,
                -1
            )

            local globalCount = #members
            local userCount = 0

            local ownerPrefix = ownerId .. '|'

            for _, member in ipairs(members) do

                if string.sub(
                    member,
                    1,
                    string.len(ownerPrefix)
                ) == ownerPrefix then

                    userCount = userCount + 1
                end
            end

            -- Per-user limit.
            if userCount >= perUserLimit then
                return {0, 1}
            end

            -- Shared global limit.
            if globalCount >= globalLimit then
                return {0, 2}
            end

            local member = ownerId .. '|' .. token

            redis.call(
                'ZADD',
                KEYS[1],
                nowMs + leaseMs,
                member
            )

            -- Retain the key long enough for abandoned leases
            -- to expire even when no further requests arrive.
            redis.call(
                'PEXPIRE',
                KEYS[1],
                leaseMs * 2
            )

            return {1, 0}

            """;


    // ============================================================
    // 2. LEASE RENEWAL SCRIPT
    // ============================================================

    /*
     * Only the exact lease owner can renew its lease.
     *
     * An expired or released lease cannot be resurrected.
     */
    private static final String RENEW_LUA = """

            local redisTime = redis.call('TIME')

            local nowMs =
                tonumber(redisTime[1]) * 1000
                + math.floor(tonumber(redisTime[2]) / 1000)

            local leaseMs = tonumber(ARGV[2])

            local currentExpiry = redis.call(
                'ZSCORE',
                KEYS[1],
                ARGV[1]
            )

            if not currentExpiry then
                return 0
            end

            if tonumber(currentExpiry) <= nowMs then

                redis.call(
                    'ZREM',
                    KEYS[1],
                    ARGV[1]
                )

                return 0
            end

            redis.call(
                'ZADD',
                KEYS[1],
                nowMs + leaseMs,
                ARGV[1]
            )

            redis.call(
                'PEXPIRE',
                KEYS[1],
                leaseMs * 2
            )

            return 1

            """;


    // ============================================================
    // 3. LEASE RELEASE SCRIPT
    // ============================================================

    /*
     * Releases only the exact lease member.
     *
     * A request cannot accidentally release another request's lease.
     */
    private static final String RELEASE_LUA = """

            return redis.call(
                'ZREM',
                KEYS[1],
                ARGV[1]
            )

            """;


    private static final DefaultRedisScript<List> ACQUIRE_SCRIPT =
            new DefaultRedisScript<>(
                    ACQUIRE_LUA,
                    List.class
            );

    private static final DefaultRedisScript<Long> RENEW_SCRIPT =
            new DefaultRedisScript<>(
                    RENEW_LUA,
                    Long.class
            );

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT =
            new DefaultRedisScript<>(
                    RELEASE_LUA,
                    Long.class
            );


    // ============================================================
    // 4. DEPENDENCIES AND CONFIGURATION
    // ============================================================

    private final StringRedisTemplate redisTemplate;

    private final TaskScheduler taskScheduler;

    private final int perUserConcurrency;

    private final int globalConcurrency;

    private final long leaseDurationMillis;

    private final long renewalIntervalMillis;


    public RagRetrievalAdmissionService(
            StringRedisTemplate redisTemplate,

            @Qualifier("ragAdmissionTaskScheduler")
            TaskScheduler taskScheduler,

            @Value("${storeapp.rag.admission.per-user-concurrency:1}")
            int perUserConcurrency,

            @Value("${storeapp.rag.admission.global-concurrency:8}")
            int globalConcurrency,

            @Value("${storeapp.rag.admission.lease-duration:90s}")
            Duration leaseDuration,

            @Value("${storeapp.rag.admission.renewal-interval:20s}")
            Duration renewalInterval
    ) {

        this.redisTemplate = redisTemplate;
        this.taskScheduler = taskScheduler;

        this.perUserConcurrency = perUserConcurrency;
        this.globalConcurrency = globalConcurrency;

        this.leaseDurationMillis = leaseDuration.toMillis();
        this.renewalIntervalMillis = renewalInterval.toMillis();

        if (perUserConcurrency < 1
                || globalConcurrency < perUserConcurrency
                || leaseDurationMillis <= 0
                || renewalIntervalMillis <= 0
                || renewalIntervalMillis * 2 >= leaseDurationMillis) {

            throw new IllegalArgumentException(
                    "Invalid RAG admission-control configuration."
            );
        }
    }


    // ============================================================
    // 5. EXECUTE A PROTECTED OPERATION
    // ============================================================

    /**
     * Executes a synchronous operation while holding a distributed
     * concurrency lease.
     *
     * The lease is always released when the operation exits.
     */
    public <T> T execute(
            UUID ownerId,
            Supplier<T> operation
    ) {

        Objects.requireNonNull(
                ownerId,
                "Owner ID is required."
        );

        Objects.requireNonNull(
                operation,
                "Operation is required."
        );

        Lease lease = acquire(ownerId);

        try {

            T result = operation.get();

            lease.complete();

            return result;

        } finally {

            lease.close();
        }
    }


    // ============================================================
    // 6. ACQUIRE A DISTRIBUTED LEASE
    // ============================================================

    private Lease acquire(UUID ownerId) {

        String token = UUID.randomUUID().toString();

        String member = ownerId + "|" + token;

        List<?> result;

        try {

            result = redisTemplate.execute(
                    ACQUIRE_SCRIPT,
                    List.of(LEASES_KEY),

                    Long.toString(leaseDurationMillis),

                    Integer.toString(perUserConcurrency),

                    Integer.toString(globalConcurrency),

                    ownerId.toString(),

                    token
            );

        } catch (DataAccessException exception) {

            log.error(
                    "Redis RAG admission failed. Rejecting request.",
                    exception
            );

            throw unavailable();
        }

        if (result == null
                || result.size() != 2
                || !(result.get(0) instanceof Number allowed)
                || !(result.get(1) instanceof Number reason)) {

            log.error("Redis returned an invalid RAG admission result.");

            throw unavailable();
        }

        if (allowed.longValue() == 0) {

            if (reason.longValue() == 1) {

                throw new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "You already have an active RAG retrieval request."
                );
            }

            if (reason.longValue() == 2) {

                throw new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "RAG retrieval capacity is temporarily full."
                );
            }

            throw unavailable();
        }

        if (allowed.longValue() != 1) {
            throw unavailable();
        }

        Lease lease = new Lease(member);

        try {

            ScheduledFuture<?> renewalTask =
                    taskScheduler.scheduleAtFixedRate(
                            () -> renew(lease),
                            Instant.now().plusMillis(
                                    renewalIntervalMillis
                            ),
                            Duration.ofMillis(renewalIntervalMillis)
                    );

            if (renewalTask == null) {
                throw new IllegalStateException(
                        "RAG lease renewal could not be scheduled."
                );
            }

            lease.setRenewalTask(renewalTask);

            return lease;

        } catch (RuntimeException exception) {

            lease.close();

            log.error(
                    "Unable to schedule RAG admission lease renewal.",
                    exception
            );

            throw unavailable();
        }
    }


    // ============================================================
    // 7. RENEW AN ACTIVE LEASE
    // ============================================================

    private void renew(Lease lease) {

        synchronized (lease.stateLock) {

            if (lease.closed) {
                return;
            }

            try {

                Long renewed = redisTemplate.execute(
                        RENEW_SCRIPT,
                        List.of(LEASES_KEY),
                        lease.member,
                        Long.toString(leaseDurationMillis)
                );

                if (renewed == null || renewed.longValue() != 1L) {

                    lease.lost = true;

                    log.error(
                            "RAG admission lease was lost. Member={}",
                            lease.member
                    );
                }

            } catch (DataAccessException exception) {

                lease.lost = true;

                log.error(
                        "Unable to renew RAG admission lease.",
                        exception
                );
            }
        }
    }


    // ============================================================
    // 8. LEASE IMPLEMENTATION
    // ============================================================

    private final class Lease implements AutoCloseable {

        private final String member;

        /*
         * Synchronizes scheduled renewal against request completion
         * and lease release.
         */
        private final Object stateLock = new Object();

        private boolean closed;
        private boolean lost;
        private boolean releaseAttempted;

        private volatile ScheduledFuture<?> renewalTask;


        private Lease(String member) {
            this.member = member;
        }


        private void setRenewalTask(ScheduledFuture<?> renewalTask) {
            this.renewalTask = renewalTask;
        }


        /**
         * Stops renewal and verifies that the lease is still valid.
         *
         * The final Redis renewal also checks expiration using
         * Redis server time, not the coordinator's clock.
         */
        private void complete() {

            synchronized (stateLock) {

                if (closed || lost) {
                    throw unavailable();
                }

                closed = true;

                ScheduledFuture<?> task = renewalTask;

                if (task != null) {
                    task.cancel(false);
                }

                try {

                    Long renewed = redisTemplate.execute(
                            RENEW_SCRIPT,
                            List.of(LEASES_KEY),
                            member,
                            Long.toString(leaseDurationMillis)
                    );

                    if (renewed == null || renewed.longValue() != 1L) {

                        lost = true;

                        throw unavailable();
                    }

                } catch (DataAccessException exception) {

                    lost = true;

                    log.error(
                            "Unable to validate RAG admission lease "
                                    + "before completing the request.",
                            exception
                    );

                    throw unavailable();
                }
            }
        }


        @Override
        public void close() {

            synchronized (stateLock) {

                if (!closed) {

                    closed = true;

                    ScheduledFuture<?> task = renewalTask;

                    if (task != null) {
                        task.cancel(false);
                    }
                }

                if (releaseAttempted) {
                    return;
                }

                releaseAttempted = true;
            }

            try {

                Long released = redisTemplate.execute(
                        RELEASE_SCRIPT,
                        List.of(LEASES_KEY),
                        member
                );

                if (released == null) {

                    log.warn(
                            "Redis returned no result while releasing "
                                    + "RAG admission lease."
                    );
                }

            } catch (DataAccessException exception) {

                /*
                 * The lease expires automatically if Redis release
                 * fails. Do not hide the original operation exception.
                 */
                log.warn(
                        "Unable to release RAG admission lease. "
                                + "Redis expiration will recover it.",
                        exception
                );
            }
        }
    }


    // ============================================================
    // 9. SERVICE-UNAVAILABLE RESPONSE
    // ============================================================

    private ResponseStatusException unavailable() {

        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "RAG retrieval is temporarily unavailable."
        );
    }
}