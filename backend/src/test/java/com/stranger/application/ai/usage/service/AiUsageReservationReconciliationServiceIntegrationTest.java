package com.stranger.application.ai.usage.service;

import com.stranger.application.ai.rag.client.RagClient;

import com.stranger.application.ai.usage.dto.ReconcileUncertainAiUsageReservationRequest;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;

import org.springframework.context.annotation.Import;

import org.springframework.dao.DataAccessException;

import org.springframework.http.HttpStatus;

import org.springframework.jdbc.core.JdbcTemplate;

import org.springframework.security.access.AccessDeniedException;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.springframework.web.server.ResponseStatusException;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;

import java.time.Instant;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import(AiUsageReservationReconciliationService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AiUsageReservationReconciliationServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_usage_reconciliation_test")
                    .withUsername("test")
                    .withPassword("test");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AiUsageReservationReconciliationService reconciliationService;

    @MockitoBean
    private RagClient ragClient;

    private UUID createUser(String role) {

        UUID userId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash,
                    role,
                    enabled,
                    created_at,
                    updated_at
                )
                VALUES (?, ?, ?, ?, TRUE, NOW(), NOW())
                """,
                userId,
                "reconciliation-" + UUID.randomUUID() + "@example.test",
                "integration-test-password-hash",
                role
        );

        return userId;
    }

    private UUID insertReservation(
            UUID ownerId,
            String status,
            String providerRequestId
    ) {

        UUID reservationId = UUID.randomUUID();
        UUID idempotencyKey = UUID.randomUUID();

        Instant uncertainAt = "UNCERTAIN".equals(status)
                ? Instant.now()
                : null;

        jdbcTemplate.update(
                """
                INSERT INTO ai_usage_reservations (
                    id,
                    idempotency_key,
                    operation_id,
                    operation_type,
                    owner_id,
                    provider,
                    model,
                    usage_family,
                    provider_attempt_number,
                    reserved_tokens,
                    status,
                    expires_at,
                    provider_request_id,
                    created_at,
                    updated_at,
                    uncertain_at
                )
                VALUES (
                    ?, ?, ?, 'DOCUMENT_INDEXING', ?,
                    'OPENAI', 'test-model', 'EMBEDDING',
                    1, 100, ?, NOW() + INTERVAL '3 minutes',
                    ?, NOW(), NOW(), ?
                )
                """,
                reservationId,
                idempotencyKey,
                UUID.randomUUID(),
                ownerId,
                status,
                providerRequestId,
                uncertainAt == null ? null : Timestamp.from(uncertainAt)
        );

        return reservationId;
    }

    private UUID findIdempotencyKey(UUID reservationId) {

        return jdbcTemplate.queryForObject(
                """
                SELECT idempotency_key
                FROM ai_usage_reservations
                WHERE id = ?
                """,
                UUID.class,
                reservationId
        );
    }

    private int countAudits(UUID reservationId) {

        return jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM ai_usage_reconciliation_audit
                WHERE reservation_id = ?
                """,
                Integer.class,
                reservationId
        );
    }

    private int countResults(UUID reservationId) {

        return jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM ai_usage_reconciliation_result result
                JOIN ai_usage_reconciliation_audit audit
                    ON audit.id = result.audit_id
                WHERE audit.reservation_id = ?
                """,
                Integer.class,
                reservationId
        );
    }

    private ReconcileUncertainAiUsageReservationRequest request(
            String reason
    ) {

        return new ReconcileUncertainAiUsageReservationRequest(
                25,
                5,
                "verified-provider-request",
                reason
        );
    }

    @Test
    void shouldCommitAuditBeforeCallingPythonAndPersistSuccessfulResult() {

        UUID ownerId = createUser("USER");
        UUID administratorId = createUser("ADMIN");

        UUID reservationId = insertReservation(
                ownerId,
                "UNCERTAIN",
                null
        );

        UUID idempotencyKey = findIdempotencyKey(reservationId);

        when(ragClient.reconcileAiUsageReservation(
                reservationId,
                idempotencyKey,
                25,
                5,
                "verified-provider-request"
        )).thenAnswer(invocation -> {

            // The audit transaction must already be committed.
            assertFalse(
                    TransactionSynchronizationManager
                            .isActualTransactionActive()
            );

            assertEquals(1, countAudits(reservationId));
            assertEquals(0, countResults(reservationId));

            return "SETTLED";
        });

        var response = reconciliationService.reconcile(
                reservationId,
                administratorId,
                request("Verified against provider usage records.")
        );

        assertEquals(reservationId, response.reservationId());
        assertEquals("SETTLED", response.status());
        assertNotNull(response.auditId());
        assertNotNull(response.createdAt());

        assertEquals(1, countAudits(reservationId));
        assertEquals(1, countResults(reservationId));

        assertEquals(
                administratorId,
                jdbcTemplate.queryForObject(
                        """
                        SELECT administrator_id
                        FROM ai_usage_reconciliation_audit
                        WHERE id = ?
                        """,
                        UUID.class,
                        response.auditId()
                )
        );

        assertEquals(
                25L,
                jdbcTemplate.queryForObject(
                        """
                        SELECT actual_input_tokens
                        FROM ai_usage_reconciliation_audit
                        WHERE id = ?
                        """,
                        Long.class,
                        response.auditId()
                )
        );

        assertEquals(
                "Verified against provider usage records.",
                jdbcTemplate.queryForObject(
                        """
                        SELECT reason
                        FROM ai_usage_reconciliation_audit
                        WHERE id = ?
                        """,
                        String.class,
                        response.auditId()
                )
        );

        verify(ragClient, times(1)).reconcileAiUsageReservation(
                reservationId,
                idempotencyKey,
                25,
                5,
                "verified-provider-request"
        );
    }

    @Test
    void shouldReuseCompletedAuditForIdenticalRetry() {

        UUID ownerId = createUser("USER");
        UUID firstAdministrator = createUser("ADMIN");
        UUID secondAdministrator = createUser("ADMIN");

        UUID reservationId = insertReservation(
                ownerId,
                "UNCERTAIN",
                null
        );

        when(ragClient.reconcileAiUsageReservation(
                eq(reservationId),
                any(UUID.class),
                eq(25L),
                eq(5L),
                eq("verified-provider-request")
        )).thenReturn("SETTLED");

        var first = reconciliationService.reconcile(
                reservationId,
                firstAdministrator,
                request("Provider dashboard confirms actual usage.")
        );

        var second = reconciliationService.reconcile(
                reservationId,
                secondAdministrator,
                request("Provider dashboard confirms actual usage.")
        );

        assertEquals(first.auditId(), second.auditId());
        assertEquals("SETTLED", second.status());

        assertEquals(1, countAudits(reservationId));
        assertEquals(1, countResults(reservationId));

        assertEquals(
                firstAdministrator,
                jdbcTemplate.queryForObject(
                        """
                        SELECT administrator_id
                        FROM ai_usage_reconciliation_audit
                        WHERE reservation_id = ?
                        """,
                        UUID.class,
                        reservationId
                )
        );

        verify(ragClient, times(1)).reconcileAiUsageReservation(
                eq(reservationId),
                any(UUID.class),
                eq(25L),
                eq(5L),
                eq("verified-provider-request")
        );
    }

    @Test
    void shouldPreservePendingAuditAfterRemoteFailureAndAllowIdenticalRetry() {

        UUID ownerId = createUser("USER");
        UUID administratorId = createUser("ADMIN");

        UUID reservationId = insertReservation(
                ownerId,
                "UNCERTAIN",
                null
        );

        UUID idempotencyKey = findIdempotencyKey(reservationId);

        when(ragClient.reconcileAiUsageReservation(
                reservationId,
                idempotencyKey,
                25,
                5,
                "verified-provider-request"
        ))
                .thenThrow(new IllegalStateException("Simulated remote timeout"))
                .thenReturn("SETTLED");

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> reconciliationService.reconcile(
                        reservationId,
                        administratorId,
                        request("Provider usage verified.")
                )
        );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE.value(),
                exception.getStatusCode().value()
        );

        assertEquals(1, countAudits(reservationId));
        assertEquals(0, countResults(reservationId));

        var retry = reconciliationService.reconcile(
                reservationId,
                administratorId,
                request("Provider usage verified.")
        );

        assertEquals("SETTLED", retry.status());

        assertEquals(1, countAudits(reservationId));
        assertEquals(1, countResults(reservationId));

        verify(ragClient, times(2)).reconcileAiUsageReservation(
                reservationId,
                idempotencyKey,
                25,
                5,
                "verified-provider-request"
        );
    }

    @Test
    void shouldRejectConflictingCommandWithoutCallingPythonAgain() {

        UUID ownerId = createUser("USER");
        UUID administratorId = createUser("ADMIN");

        UUID reservationId = insertReservation(
                ownerId,
                "UNCERTAIN",
                null
        );

        UUID idempotencyKey = findIdempotencyKey(reservationId);

        when(ragClient.reconcileAiUsageReservation(
                reservationId,
                idempotencyKey,
                25,
                5,
                "verified-provider-request"
        )).thenThrow(new IllegalStateException("Simulated remote timeout"));

        assertThrows(
                ResponseStatusException.class,
                () -> reconciliationService.reconcile(
                        reservationId,
                        administratorId,
                        request("Original reason.")
                )
        );

        ResponseStatusException conflict = assertThrows(
                ResponseStatusException.class,
                () -> reconciliationService.reconcile(
                        reservationId,
                        administratorId,
                        new ReconcileUncertainAiUsageReservationRequest(
                                20,
                                10,
                                "verified-provider-request",
                                "Different reason."
                        )
                )
        );

        assertEquals(
                HttpStatus.CONFLICT.value(),
                conflict.getStatusCode().value()
        );

        assertEquals(1, countAudits(reservationId));
        assertEquals(0, countResults(reservationId));

        verify(ragClient, times(1)).reconcileAiUsageReservation(
                reservationId,
                idempotencyKey,
                25,
                5,
                "verified-provider-request"
        );
    }

    @Test
    void shouldRejectReservationThatIsNotUncertain() {

        UUID ownerId = createUser("USER");
        UUID administratorId = createUser("ADMIN");

        UUID reservationId = insertReservation(
                ownerId,
                "RESERVED",
                null
        );

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> reconciliationService.reconcile(
                        reservationId,
                        administratorId,
                        request("Attempt to reconcile reserved record.")
                )
        );

        assertEquals(
                HttpStatus.CONFLICT.value(),
                exception.getStatusCode().value()
        );

        assertEquals(0, countAudits(reservationId));

        verifyNoInteractions(ragClient);
    }

    @Test
    void shouldRejectProviderRequestIdConflictingWithStoredValue() {

        UUID ownerId = createUser("USER");
        UUID administratorId = createUser("ADMIN");

        UUID reservationId = insertReservation(
                ownerId,
                "UNCERTAIN",
                "stored-provider-request"
        );

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> reconciliationService.reconcile(
                        reservationId,
                        administratorId,
                        request("Provider request ID conflicts.")
                )
        );

        assertEquals(
                HttpStatus.CONFLICT.value(),
                exception.getStatusCode().value()
        );

        assertEquals(0, countAudits(reservationId));

        verifyNoInteractions(ragClient);
    }

    @Test
    void shouldRejectUpdatesDeletesAndTruncatesOnImmutableAuditAndResultRecords() {

        UUID ownerId = createUser("USER");
        UUID administratorId = createUser("ADMIN");

        UUID reservationId = insertReservation(
                ownerId,
                "UNCERTAIN",
                null
        );

        when(ragClient.reconcileAiUsageReservation(
                eq(reservationId),
                any(UUID.class),
                eq(25L),
                eq(5L),
                eq("verified-provider-request")
        )).thenReturn("SETTLED");

        var response = reconciliationService.reconcile(
                reservationId,
                administratorId,
                request("Immutable audit verification.")
        );

        assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.update(
                        """
                        UPDATE ai_usage_reconciliation_audit
                        SET reason = 'tampered'
                        WHERE id = ?
                        """,
                        response.auditId()
                )
        );

        assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.update(
                        """
                        UPDATE ai_usage_reconciliation_result
                        SET result_status = 'ALREADY_SETTLED'
                        WHERE audit_id = ?
                        """,
                        response.auditId()
                )
        );

        // DELETE must be rejected for both immutable tables.

        assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.update(
                        "DELETE FROM ai_usage_reconciliation_audit WHERE id = ?",
                        response.auditId()
                )
        );

        assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.update(
                        "DELETE FROM ai_usage_reconciliation_result WHERE audit_id = ?",
                        response.auditId()
                )
        );

        // TRUNCATE must be rejected for both immutable tables.

        assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.execute(
                        "TRUNCATE TABLE ai_usage_reconciliation_audit"
                )
        );

        assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.execute(
                        "TRUNCATE TABLE ai_usage_reconciliation_result"
                )
        );

        // Confirm the response timestamp matches PostgreSQL exactly.

        Instant persistedCreatedAt = jdbcTemplate.queryForObject(
                """
                SELECT created_at
                FROM ai_usage_reconciliation_audit
                WHERE id = ?
                """,
                (resultSet, rowNumber) ->
                        resultSet.getTimestamp("created_at").toInstant(),
                response.auditId()
        );

        assertEquals(persistedCreatedAt, response.createdAt());

        assertEquals(
                "Immutable audit verification.",
                jdbcTemplate.queryForObject(
                        """
                        SELECT reason
                        FROM ai_usage_reconciliation_audit
                        WHERE id = ?
                        """,
                        String.class,
                        response.auditId()
                )
        );

        assertEquals(
                "SETTLED",
                jdbcTemplate.queryForObject(
                        """
                        SELECT result_status
                        FROM ai_usage_reconciliation_result
                        WHERE audit_id = ?
                        """,
                        String.class,
                        response.auditId()
                )
        );
    }
}