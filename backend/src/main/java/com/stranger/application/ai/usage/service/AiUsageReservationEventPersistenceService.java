package com.stranger.application.ai.usage.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Persists Redis AI usage lifecycle events into PostgreSQL.
 *
 * IMPORTANT:
 *
 * Redis is the atomic accounting authority for token reservations.
 * PostgreSQL is the durable history and reporting authority.
 *
 * This service makes database persistence idempotent because
 * Redis consumer groups can redeliver messages.
 *
 * It also tolerates events being processed out of order.
 */
@Service
public class AiUsageReservationEventPersistenceService {

    private static final String UPSERT_RESERVATION_SQL = """
            INSERT INTO ai_usage_reservations (
                id,
                idempotency_key,
                operation_id,
                operation_type,
                owner_id,
                ai_job_id,
                index_version_id,
                provider,
                model,
                usage_family,
                job_attempt_number,
                provider_attempt_number,
                reserved_tokens,
                actual_input_tokens,
                actual_output_tokens,
                actual_total_tokens,
                status,
                expires_at,
                provider_request_id,
                created_at,
                updated_at,
                settled_at,
                uncertain_at,
                released_at
            )
            VALUES (
                CAST(? AS UUID),
                CAST(? AS UUID),
                CAST(? AS UUID),
                ?,
                CAST(? AS UUID),
                CAST(? AS UUID),
                CAST(? AS UUID),
                ?, ?, ?,
                CAST(? AS INTEGER),
                CAST(? AS INTEGER),
                CAST(? AS BIGINT),
                CAST(? AS BIGINT),
                CAST(? AS BIGINT),
                CAST(? AS BIGINT),
                ?,
                ?,
                ?,
                ?, ?, ?, ?, ?
            )
            ON CONFLICT (id) DO UPDATE SET

                status = CASE

                    WHEN ai_usage_reservations.status
                        IN ('SETTLED', 'RELEASED')
                    THEN ai_usage_reservations.status

                    WHEN EXCLUDED.status = 'SETTLED'
                    THEN 'SETTLED'

                    WHEN EXCLUDED.status = 'RELEASED'
                        AND ai_usage_reservations.status = 'RESERVED'
                    THEN 'RELEASED'

                    WHEN EXCLUDED.status = 'UNCERTAIN'
                        AND ai_usage_reservations.status = 'RESERVED'
                    THEN 'UNCERTAIN'

                    ELSE ai_usage_reservations.status

                END,

                actual_input_tokens = CASE

                    WHEN ai_usage_reservations.status = 'SETTLED'
                    THEN ai_usage_reservations.actual_input_tokens

                    WHEN EXCLUDED.status = 'SETTLED'
                        AND ai_usage_reservations.status
                            IN ('RESERVED', 'UNCERTAIN')
                    THEN EXCLUDED.actual_input_tokens

                    ELSE ai_usage_reservations.actual_input_tokens

                END,

                actual_output_tokens = CASE

                    WHEN ai_usage_reservations.status = 'SETTLED'
                    THEN ai_usage_reservations.actual_output_tokens

                    WHEN EXCLUDED.status = 'SETTLED'
                        AND ai_usage_reservations.status
                            IN ('RESERVED', 'UNCERTAIN')
                    THEN EXCLUDED.actual_output_tokens

                    ELSE ai_usage_reservations.actual_output_tokens

                END,

                actual_total_tokens = CASE

                    WHEN ai_usage_reservations.status = 'SETTLED'
                    THEN ai_usage_reservations.actual_total_tokens

                    WHEN EXCLUDED.status = 'SETTLED'
                        AND ai_usage_reservations.status
                            IN ('RESERVED', 'UNCERTAIN')
                    THEN EXCLUDED.actual_total_tokens

                    ELSE ai_usage_reservations.actual_total_tokens

                END,

                provider_request_id = CASE

                    WHEN EXCLUDED.status IN ('SETTLED', 'UNCERTAIN')
                        AND ai_usage_reservations.status
                            IN ('RESERVED', 'UNCERTAIN')
                        AND NULLIF(EXCLUDED.provider_request_id, '') IS NOT NULL
                        AND (
                            NULLIF(
                                ai_usage_reservations.provider_request_id,
                                ''
                            ) IS NULL
                            OR ai_usage_reservations.provider_request_id
                                = EXCLUDED.provider_request_id
                        )
                    THEN NULLIF(EXCLUDED.provider_request_id, '')

                    ELSE ai_usage_reservations.provider_request_id

                END,

                settled_at = CASE

                    WHEN EXCLUDED.status = 'SETTLED'
                        AND ai_usage_reservations.status
                            IN ('RESERVED', 'UNCERTAIN')
                    THEN EXCLUDED.settled_at

                    ELSE ai_usage_reservations.settled_at

                END,

                uncertain_at = CASE

                    WHEN EXCLUDED.status = 'SETTLED'
                        AND ai_usage_reservations.status
                            IN ('RESERVED', 'UNCERTAIN')
                    THEN NULL

                    WHEN EXCLUDED.status = 'UNCERTAIN'
                        AND ai_usage_reservations.status = 'RESERVED'
                    THEN EXCLUDED.uncertain_at

                    ELSE ai_usage_reservations.uncertain_at

                END,

                released_at = CASE

                    WHEN EXCLUDED.status = 'RELEASED'
                        AND ai_usage_reservations.status = 'RESERVED'
                    THEN EXCLUDED.released_at

                    ELSE ai_usage_reservations.released_at

                END,

                updated_at = GREATEST(
                    ai_usage_reservations.updated_at,
                    EXCLUDED.updated_at
                )

            WHERE
                ai_usage_reservations.idempotency_key =
                    EXCLUDED.idempotency_key

                AND ai_usage_reservations.operation_id =
                    EXCLUDED.operation_id

                AND ai_usage_reservations.operation_type =
                    EXCLUDED.operation_type

                AND ai_usage_reservations.owner_id =
                    EXCLUDED.owner_id

                AND ai_usage_reservations.ai_job_id
                    IS NOT DISTINCT FROM EXCLUDED.ai_job_id

                AND ai_usage_reservations.index_version_id
                    IS NOT DISTINCT FROM EXCLUDED.index_version_id

                AND ai_usage_reservations.job_attempt_number
                    IS NOT DISTINCT FROM EXCLUDED.job_attempt_number

                AND ai_usage_reservations.provider = EXCLUDED.provider

                AND ai_usage_reservations.model = EXCLUDED.model

                AND ai_usage_reservations.usage_family =
                    EXCLUDED.usage_family

                AND ai_usage_reservations.provider_attempt_number =
                    EXCLUDED.provider_attempt_number

                AND ai_usage_reservations.reserved_tokens =
                    EXCLUDED.reserved_tokens

                AND ai_usage_reservations.expires_at =
                    EXCLUDED.expires_at

                AND ai_usage_reservations.created_at =
                    EXCLUDED.created_at

                AND (
                    EXCLUDED.status <> 'SETTLED'

                    OR ai_usage_reservations.status <> 'SETTLED'

                    OR (
                        ai_usage_reservations.actual_input_tokens
                            IS NOT DISTINCT FROM
                            EXCLUDED.actual_input_tokens

                        AND ai_usage_reservations.actual_output_tokens
                            IS NOT DISTINCT FROM
                            EXCLUDED.actual_output_tokens

                        AND ai_usage_reservations.actual_total_tokens
                            IS NOT DISTINCT FROM
                            EXCLUDED.actual_total_tokens

                        AND ai_usage_reservations.provider_request_id
                            IS NOT DISTINCT FROM
                            EXCLUDED.provider_request_id

                        AND ai_usage_reservations.settled_at
                            IS NOT DISTINCT FROM
                            EXCLUDED.settled_at
                    )
                )

            RETURNING status
            """;

    private static final String INSERT_USAGE_EVENT_SQL = """
            INSERT INTO ai_usage_events (
                id,
                reservation_id,
                owner_id,
                ai_job_id,
                index_version_id,
                operation_id,
                operation_type,
                provider,
                model,
                usage_family,
                input_tokens,
                output_tokens,
                total_tokens,
                provider_request_id,
                occurred_at
            )
            SELECT
                ?,
                r.id,
                r.owner_id,
                r.ai_job_id,
                r.index_version_id,
                r.operation_id,
                r.operation_type,
                r.provider,
                r.model,
                r.usage_family,
                r.actual_input_tokens,
                r.actual_output_tokens,
                r.actual_total_tokens,
                r.provider_request_id,
                r.settled_at
            FROM ai_usage_reservations r
            WHERE r.id = ?
              AND r.status = 'SETTLED'
            ON CONFLICT (reservation_id) DO NOTHING
            """;

    private final JdbcTemplate jdbcTemplate;

    public AiUsageReservationEventPersistenceService(
            JdbcTemplate jdbcTemplate
    ) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Persists one Redis lifecycle event.
     *
     * The transaction covers both reservation reconciliation
     * and settled usage-event creation.
     */
    @Transactional
    public void persist(Map<String, String> fields) {

        ReservationEvent event = ReservationEvent.from(fields);

        String persistedStatus = jdbcTemplate.queryForObject(
                UPSERT_RESERVATION_SQL,
                String.class,

                event.reservationId().toString(),
                event.idempotencyKey().toString(),
                event.operationId().toString(),
                event.operationType(),
                event.ownerId().toString(),

                uuidString(event.aiJobId()),
                uuidString(event.indexVersionId()),

                event.provider(),
                event.model(),
                event.usageFamily(),

                integerString(event.jobAttemptNumber()),
                Integer.toString(event.providerAttemptNumber()),
                Long.toString(event.reservedTokens()),

                longString(event.actualInputTokens()),
                longString(event.actualOutputTokens()),
                longString(event.actualTotalTokens()),

                event.eventType(),

                event.expiresAt(),
                event.providerRequestId(),

                event.createdAt(),
                event.occurredAt(),

                timestampFor(event, "SETTLED"),
                timestampFor(event, "UNCERTAIN"),
                timestampFor(event, "RELEASED")
        );

        if ("SETTLED".equals(event.eventType())
                && !"SETTLED".equals(persistedStatus)) {

            throw new IllegalStateException(
                    "A SETTLED event conflicts with the persisted "
                            + "reservation state: " + event.reservationId()
            );
        }

        if ("RELEASED".equals(event.eventType())
                && !"RELEASED".equals(persistedStatus)) {

            throw new IllegalStateException(
                    "A RELEASED event conflicts with the persisted "
                            + "reservation state: " + event.reservationId()
            );
        }

        /*
         * If a late SETTLED event is received after UNCERTAIN,
         * the upsert transitions the reservation to SETTLED.
         *
         * The INSERT SELECT creates usage history from the final
         * database reservation, not from potentially stale event data.
         *
         * The unique reservation_id constraint prevents duplicates.
         */
        if ("SETTLED".equals(persistedStatus)) {

            jdbcTemplate.update(
                    INSERT_USAGE_EVENT_SQL,
                    UUID.randomUUID(),
                    event.reservationId()
            );
        }
    }

    private static Timestamp timestampFor(
            ReservationEvent event,
            String status
    ) {

        if (!status.equals(event.eventType())) {
            return null;
        }

        return event.occurredAt();
    }

    private static String uuidString(UUID value) {

        return value == null ? null : value.toString();
    }

    private static String integerString(Integer value) {

        return value == null ? null : value.toString();
    }

    private static String longString(Long value) {

        return value == null ? null : value.toString();
    }

    private record ReservationEvent(
            UUID reservationId,
            UUID idempotencyKey,
            UUID ownerId,
            UUID operationId,
            String operationType,
            UUID aiJobId,
            UUID indexVersionId,
            Integer jobAttemptNumber,
            String provider,
            String model,
            String usageFamily,
            int providerAttemptNumber,
            long reservedTokens,
            Long actualInputTokens,
            Long actualOutputTokens,
            Long actualTotalTokens,
            String eventType,
            String providerRequestId,
            Timestamp createdAt,
            Timestamp expiresAt,
            Timestamp occurredAt
    ) {

        private static ReservationEvent from(
                Map<String, String> fields
        ) {

            if (fields == null) {
                throw new IllegalArgumentException(
                        "AI usage event fields are required."
                );
            }

            String eventType = required(fields, "event_type");

            if (!eventType.equals("RESERVED")
                    && !eventType.equals("SETTLED")
                    && !eventType.equals("RELEASED")
                    && !eventType.equals("UNCERTAIN")) {

                throw new IllegalArgumentException(
                        "Unsupported AI usage event type: " + eventType
                );
            }

            Long actualInput = optionalLong(
                    fields,
                    "actual_input_tokens"
            );

            Long actualOutput = optionalLong(
                    fields,
                    "actual_output_tokens"
            );

            Long actualTotal = optionalLong(
                    fields,
                    "actual_total_tokens"
            );

            if ("SETTLED".equals(eventType)) {

                if (actualInput == null
                        || actualOutput == null
                        || actualTotal == null
                        || actualInput + actualOutput != actualTotal
                        || actualTotal <= 0) {

                    throw new IllegalArgumentException(
                            "SETTLED event contains invalid actual token usage."
                    );
                }

            } else {

                actualInput = null;
                actualOutput = null;
                actualTotal = null;
            }

            return new ReservationEvent(
                    requiredUuid(fields, "reservation_id"),
                    requiredUuid(fields, "idempotency_key"),
                    requiredUuid(fields, "owner_id"),
                    requiredUuid(fields, "operation_id"),
                    required(fields, "operation_type"),
                    optionalUuid(fields, "ai_job_id"),
                    optionalUuid(fields, "index_version_id"),
                    optionalInteger(fields, "job_attempt_number"),
                    required(fields, "provider"),
                    required(fields, "model"),
                    required(fields, "usage_family"),
                    requiredInteger(fields, "provider_attempt_number"),
                    requiredLong(fields, "reserved_tokens"),
                    actualInput,
                    actualOutput,
                    actualTotal,
                    eventType,
                    optional(fields, "provider_request_id"),
                    timestamp(fields, "created_at_ms"),
                    timestamp(fields, "expires_at_ms"),
                    timestamp(fields, "occurred_at_ms")
            );
        }

        private static String required(
                Map<String, String> fields,
                String name
        ) {

            String value = fields.get(name);

            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(
                        "Missing required AI usage event field: " + name
                );
            }

            return value;
        }

        private static String optional(
                Map<String, String> fields,
                String name
        ) {

            String value = fields.get(name);

            return value == null || value.isBlank()
                    ? null
                    : value;
        }

        private static UUID requiredUuid(
                Map<String, String> fields,
                String name
        ) {

            return UUID.fromString(required(fields, name));
        }

        private static UUID optionalUuid(
                Map<String, String> fields,
                String name
        ) {

            String value = optional(fields, name);

            return value == null ? null : UUID.fromString(value);
        }

        private static Long optionalLong(
                Map<String, String> fields,
                String name
        ) {

            String value = optional(fields, name);

            return value == null ? null : Long.parseLong(value);
        }

        private static long requiredLong(
                Map<String, String> fields,
                String name
        ) {

            return Long.parseLong(required(fields, name));
        }

        private static int requiredInteger(
                Map<String, String> fields,
                String name
        ) {

            return Integer.parseInt(required(fields, name));
        }

        private static Integer optionalInteger(
                Map<String, String> fields,
                String name
        ) {

            String value = optional(fields, name);

            return value == null ? null : Integer.valueOf(value);
        }

        private static Timestamp timestamp(
                Map<String, String> fields,
                String name
        ) {

            return Timestamp.from(
                    Instant.ofEpochMilli(requiredLong(fields, name))
            );
        }
    }
}