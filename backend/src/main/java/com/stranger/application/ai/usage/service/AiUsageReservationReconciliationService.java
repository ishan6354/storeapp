package com.stranger.application.ai.usage.service;

import com.stranger.application.ai.rag.client.RagClient;

import com.stranger.application.ai.usage.dto.AiUsageReservationReconciliationResponse;
import com.stranger.application.ai.usage.dto.ReconcileUncertainAiUsageReservationRequest;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;

import java.time.Instant;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Coordinates administrative reconciliation of uncertain AI usage.
 *
 * The audit command is committed before contacting Python RAG.
 * The remote request is never executed inside a PostgreSQL transaction.
 */
@Service
public class AiUsageReservationReconciliationService {

    private static final long MAX_SAFE_TOKENS = 9_007_199_254L;

    private static final String FIND_RESERVATION_SQL = """
            SELECT
                idempotency_key,
                status,
                provider_request_id
            FROM ai_usage_reservations
            WHERE id = ?
            FOR UPDATE
            """;

    private static final String FIND_AUDIT_SQL = """
            SELECT
                id,
                actual_input_tokens,
                actual_output_tokens,
                provider_request_id,
                reason,
                created_at
            FROM ai_usage_reconciliation_audit
            WHERE reservation_id = ?
            """;

    private static final String INSERT_AUDIT_SQL = """
            INSERT INTO ai_usage_reconciliation_audit (
                id,
                reservation_id,
                administrator_id,
                actual_input_tokens,
                actual_output_tokens,
                provider_request_id,
                reason
            )
            VALUES (?, ?, ?, ?, ?, ?, ?)
            RETURNING created_at
            """;

    private static final String FIND_RESULT_SQL = """
            SELECT result_status
            FROM ai_usage_reconciliation_result
            WHERE audit_id = ?
            """;

    private final JdbcTemplate jdbcTemplate;

    private final TransactionTemplate transactionTemplate;

    private final RagClient ragClient;

    public AiUsageReservationReconciliationService(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            RagClient ragClient
    ) {

        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate =
                new TransactionTemplate(transactionManager);
        this.ragClient = ragClient;
    }

    /**
     * Reconciles one uncertain reservation.
     *
     * Step 1: persist or retrieve the immutable audit command.
     * Step 2: call Python RAG outside the database transaction.
     * Step 3: persist the immutable successful result.
     */
    public AiUsageReservationReconciliationResponse reconcile(
            UUID reservationId,
            UUID administratorId,
            ReconcileUncertainAiUsageReservationRequest request
    ) {

        Objects.requireNonNull(
                reservationId,
                "Reservation ID is required."
        );

        Objects.requireNonNull(
                administratorId,
                "Administrator ID is required."
        );

        validateRequest(request);

        PreparedCommand command = Objects.requireNonNull(
                transactionTemplate.execute(
                        transactionStatus -> prepareCommand(
                                reservationId,
                                administratorId,
                                request
                        )
                ),
                "Unable to prepare reconciliation command."
        );

        // A previously completed reconciliation does not need
        // another network request.
        if (command.resultStatus() != null) {

            return response(
                    command,
                    command.resultStatus()
            );
        }

        final String remoteStatus;

        try {

            remoteStatus = ragClient.reconcileAiUsageReservation(
                    reservationId,
                    command.idempotencyKey(),
                    request.actualInputTokens(),
                    request.actualOutputTokens(),
                    command.providerRequestId()
            );

        } catch (IllegalStateException exception) {

            throw translateRemoteFailure(exception);
        }

        // This transaction starts only after Python has confirmed
        // that Redis successfully settled the reservation.
        String persistedStatus = Objects.requireNonNull(
                transactionTemplate.execute(
                        transactionStatus ->
                                recordResult(command.auditId(), remoteStatus)
                ),
                "Unable to persist reconciliation result."
        );

        return response(command, persistedStatus);
    }

    /**
     * Locks the reservation row to serialize competing admin commands.
     *
     * The first command becomes immutable. Subsequent attempts must
     * provide identical token counts and reason.
     */
    private PreparedCommand prepareCommand(
            UUID reservationId,
            UUID administratorId,
            ReconcileUncertainAiUsageReservationRequest request
    ) {

        List<ReservationSnapshot> reservations = jdbcTemplate.query(
                FIND_RESERVATION_SQL,
                (resultSet, rowNumber) -> new ReservationSnapshot(
                        resultSet.getObject("idempotency_key", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getString("provider_request_id")
                ),
                reservationId
        );

        if (reservations.isEmpty()) {

            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "AI usage reservation was not found."
            );
        }

        ReservationSnapshot reservation = reservations.get(0);

        List<AuditCommand> existingCommands = jdbcTemplate.query(
                FIND_AUDIT_SQL,
                (resultSet, rowNumber) -> new AuditCommand(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getLong("actual_input_tokens"),
                        resultSet.getLong("actual_output_tokens"),
                        resultSet.getString("provider_request_id"),
                        resultSet.getString("reason"),
                        resultSet.getTimestamp("created_at").toInstant()
                ),
                reservationId
        );

        String requestedProviderRequestId =
                normalizeOptional(request.providerRequestId());

        if (!existingCommands.isEmpty()) {

            AuditCommand existing = existingCommands.get(0);

            verifyIdenticalCommand(
                    existing,
                    request,
                    requestedProviderRequestId
            );

            String existingResult = findResult(existing.auditId());

            return new PreparedCommand(
                    existing.auditId(),
                    reservation.idempotencyKey(),
                    existing.providerRequestId(),
                    existing.createdAt(),
                    existingResult
            );
        }

        if (!"UNCERTAIN".equals(reservation.status())) {

            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Only uncertain AI usage reservations can be reconciled."
            );
        }

        String storedProviderRequestId =
                normalizeOptional(reservation.providerRequestId());

        if (requestedProviderRequestId != null
                && storedProviderRequestId != null
                && !requestedProviderRequestId.equals(
                        storedProviderRequestId
                )) {

            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Provider request ID conflicts with the recorded reservation."
            );
        }

        String effectiveProviderRequestId =
                requestedProviderRequestId != null
                        ? requestedProviderRequestId
                        : storedProviderRequestId;

        UUID auditId = UUID.randomUUID();

        Instant createdAt = jdbcTemplate.queryForObject(
                INSERT_AUDIT_SQL,
                (resultSet, rowNumber) ->
                        resultSet.getTimestamp("created_at").toInstant(),
                auditId,
                reservationId,
                administratorId,
                request.actualInputTokens(),
                request.actualOutputTokens(),
                effectiveProviderRequestId,
                request.reason().strip()
        );

        return new PreparedCommand(
                auditId,
                reservation.idempotencyKey(),
                effectiveProviderRequestId,
                Objects.requireNonNull(createdAt),
                null
        );
    }

    /**
     * Prevents a retry from changing the original administrative command.
     *
     * Another administrator may resume the exact existing command,
     * but the original administrator identity is never changed.
     */
    private void verifyIdenticalCommand(
            AuditCommand existing,
            ReconcileUncertainAiUsageReservationRequest request,
            String requestedProviderRequestId
    ) {

        boolean sameRequest =
                existing.actualInputTokens()
                        == request.actualInputTokens()
                && existing.actualOutputTokens()
                        == request.actualOutputTokens()
                && existing.reason().equals(request.reason().strip());

        if (!sameRequest) {

            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "A different reconciliation command already exists."
            );
        }

        if (requestedProviderRequestId != null
                && !requestedProviderRequestId.equals(
                        existing.providerRequestId()
                )) {

            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Provider request ID cannot be changed after audit creation."
            );
        }
    }

    /**
     * Returns an already-persisted result, if one exists.
     */
    private String findResult(UUID auditId) {

        List<String> results = jdbcTemplate.query(
                FIND_RESULT_SQL,
                (resultSet, rowNumber) ->
                        resultSet.getString("result_status"),
                auditId
        );

        return results.isEmpty() ? null : results.get(0);
    }

    /**
     * Inserts a result without modifying any existing immutable record.
     *
     * Concurrent identical requests may race here. ON CONFLICT ensures
     * that only the first confirmed result is retained.
     */
    private String recordResult(
            UUID auditId,
            String remoteStatus
    ) {

        if (!"SETTLED".equals(remoteStatus)
                && !"ALREADY_SETTLED".equals(remoteStatus)) {

            throw new IllegalStateException(
                    "Python RAG returned an unsupported reconciliation result."
            );
        }

        jdbcTemplate.update(
                """
                INSERT INTO ai_usage_reconciliation_result (
                    audit_id,
                    result_status
                )
                VALUES (?, ?)
                ON CONFLICT (audit_id) DO NOTHING
                """,
                auditId,
                remoteStatus
        );

        return Objects.requireNonNull(
                findResult(auditId),
                "Reconciliation result was not persisted."
        );
    }

    private void validateRequest(
            ReconcileUncertainAiUsageReservationRequest request
    ) {

        if (request == null) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Reconciliation request is required."
            );
        }

        long input = request.actualInputTokens();
        long output = request.actualOutputTokens();

        if (input < 0
                || output < 0
                || output > MAX_SAFE_TOKENS
                || input > MAX_SAFE_TOKENS - output
                || input + output == 0) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Actual token counts are outside the supported range."
            );
        }

        if (request.reason() == null
                || request.reason().strip().isEmpty()
                || request.reason().strip().length() > 1000) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "A reconciliation reason between 1 and 1000 characters is required."
            );
        }

        if (request.providerRequestId() != null
                && request.providerRequestId().length() > 255) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Provider request ID cannot exceed 255 characters."
            );
        }
    }

    private String normalizeOptional(String value) {

        return value == null || value.isBlank() ? null : value;
    }

    /**
     * Converts remote HTTP conflicts into a meaningful API response.
     * Timeouts and other remote failures leave the audit pending.
     */
    private ResponseStatusException translateRemoteFailure(
            IllegalStateException exception
    ) {

        Throwable cause = exception;

        while (cause != null) {

            if (cause instanceof RestClientResponseException response) {

                int status = response.getStatusCode().value();

                if (status == 409) {
                    return new ResponseStatusException(
                            HttpStatus.CONFLICT,
                            "Python RAG rejected the reconciliation because reservation state or usage conflicts."
                    );
                }

                if (status == 422) {
                    return new ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "Python RAG rejected the supplied usage values."
                    );
                }

                if (status == 404) {
                    return new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "Python RAG could not find the reservation."
                    );
                }
            }

            cause = cause.getCause();
        }

        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Python RAG could not confirm reconciliation. The original audit command remains available for an identical retry.",
                exception
        );
    }

    private AiUsageReservationReconciliationResponse response(
            PreparedCommand command,
            String resultStatus
    ) {

        UUID reservationId = jdbcTemplate.queryForObject(
                """
                SELECT reservation_id
                FROM ai_usage_reconciliation_audit
                WHERE id = ?
                """,
                UUID.class,
                command.auditId()
        );

        return new AiUsageReservationReconciliationResponse(
                reservationId,
                command.auditId(),
                resultStatus,
                command.createdAt()
        );
    }

    private record ReservationSnapshot(
            UUID idempotencyKey,
            String status,
            String providerRequestId
    ) {
    }

    private record AuditCommand(
            UUID auditId,
            long actualInputTokens,
            long actualOutputTokens,
            String providerRequestId,
            String reason,
            Instant createdAt
    ) {
    }

    private record PreparedCommand(
            UUID auditId,
            UUID idempotencyKey,
            String providerRequestId,
            Instant createdAt,
            String resultStatus
    ) {
    }
}
