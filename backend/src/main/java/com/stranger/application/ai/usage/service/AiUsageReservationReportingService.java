package com.stranger.application.ai.usage.service;

import com.stranger.application.ai.usage.dto.UncertainAiUsageReservationResponse;

import lombok.RequiredArgsConstructor;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;

import java.time.Duration;
import java.time.Instant;

import java.util.List;
import java.util.UUID;

/**
 * Read-only reporting queries for AI usage reservations.
 *
 * This service never modifies Redis reservations or database rows.
 */
@Service
@RequiredArgsConstructor
public class AiUsageReservationReportingService {

    private static final int MAX_PAGE_SIZE = 100;

    private static final String COUNT_UNCERTAIN_SQL = """
            SELECT COUNT(*)
            FROM ai_usage_reservations
            WHERE status = 'UNCERTAIN'
            """;

    private static final String FIND_UNCERTAIN_SQL = """
            SELECT
                id,
                owner_id,
                operation_id,
                operation_type,
                ai_job_id,
                index_version_id,
                provider,
                model,
                usage_family,
                provider_attempt_number,
                reserved_tokens,
                provider_request_id,
                created_at,
                uncertain_at
            FROM ai_usage_reservations
            WHERE status = 'UNCERTAIN'
            ORDER BY uncertain_at ASC, id ASC
            LIMIT ?
            OFFSET ?
            """;

    private final JdbcTemplate jdbcTemplate;

    /**
     * Returns uncertain reservations, oldest first.
     *
     * A single reference time is used for the entire page so that
     * every returned duration is calculated consistently.
     */
    public Page<UncertainAiUsageReservationResponse> findUncertainReservations(
            int page,
            int size
    ) {

        if (page < 0) {
            throw new IllegalArgumentException(
                    "Page number cannot be negative."
            );
        }

        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException(
                    "Page size must be between 1 and 100."
            );
        }

        long offset = (long) page * size;

        Long total = jdbcTemplate.queryForObject(
                COUNT_UNCERTAIN_SQL,
                Long.class
        );

        Instant observedAt = Instant.now();

        List<UncertainAiUsageReservationResponse> reservations =
                jdbcTemplate.query(
                        FIND_UNCERTAIN_SQL,
                        (resultSet, rowNumber) -> {

                            Instant createdAt = resultSet
                                    .getTimestamp("created_at")
                                    .toInstant();

                            Timestamp uncertainTimestamp =
                                    resultSet.getTimestamp("uncertain_at");

                            if (uncertainTimestamp == null) {
                                throw new IllegalStateException(
                                        "UNCERTAIN reservation has no "
                                                + "uncertain_at timestamp."
                                );
                            }

                            Instant uncertainAt =
                                    uncertainTimestamp.toInstant();

                            long durationMillis = Math.max(
                                    0L,
                                    Duration.between(
                                            uncertainAt,
                                            observedAt
                                    ).toMillis()
                            );

                            return new UncertainAiUsageReservationResponse(
                                    resultSet.getObject("id", UUID.class),
                                    resultSet.getObject("owner_id", UUID.class),
                                    resultSet.getObject("operation_id", UUID.class),
                                    resultSet.getString("operation_type"),
                                    resultSet.getObject("ai_job_id", UUID.class),
                                    resultSet.getObject(
                                            "index_version_id",
                                            UUID.class
                                    ),
                                    resultSet.getString("provider"),
                                    resultSet.getString("model"),
                                    resultSet.getString("usage_family"),
                                    resultSet.getInt("provider_attempt_number"),
                                    resultSet.getLong("reserved_tokens"),
                                    resultSet.getString("provider_request_id"),
                                    createdAt,
                                    uncertainAt,
                                    durationMillis
                            );
                        },
                        size,
                        offset
                );

        return new PageImpl<>(
                reservations,
                PageRequest.of(page, size),
                total == null ? 0L : total
        );
    }
}
