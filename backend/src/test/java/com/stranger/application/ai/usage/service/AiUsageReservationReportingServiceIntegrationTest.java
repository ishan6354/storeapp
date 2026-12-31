package com.stranger.application.ai.usage.service;

import com.stranger.application.ai.usage.dto.UncertainAiUsageReservationResponse;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;

import org.springframework.context.annotation.Import;

import org.springframework.jdbc.core.JdbcTemplate;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;

import java.time.Instant;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import(AiUsageReservationReportingService.class)
class AiUsageReservationReportingServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_usage_reporting_test")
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
    private AiUsageReservationReportingService reportingService;

    private UUID createOwner() {

        UUID ownerId = UUID.randomUUID();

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
                VALUES (?, ?, ?, 'USER', TRUE, NOW(), NOW())
                """,
                ownerId,
                "report-" + UUID.randomUUID() + "@example.test",
                "integration-test-password-hash"
        );

        return ownerId;
    }

    private UUID insertUncertainReservation(
            UUID ownerId,
            Instant uncertainAt,
            String providerRequestId
    ) {

        UUID reservationId = UUID.randomUUID();
        Instant createdAt = uncertainAt.minusSeconds(10);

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
                    1, 100, 'UNCERTAIN',
                    ?, ?, ?, ?, ?
                )
                """,
                reservationId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                ownerId,
                Timestamp.from(uncertainAt.plusSeconds(180)),
                providerRequestId,
                Timestamp.from(createdAt),
                Timestamp.from(uncertainAt),
                Timestamp.from(uncertainAt)
        );

        return reservationId;
    }

    @Test
    void shouldReturnUncertainReservationsOldestFirstWithPagination() {

        UUID ownerId = createOwner();

        Instant now = Instant.now();

        UUID oldestId = insertUncertainReservation(
                ownerId,
                now.minusSeconds(60),
                "request-oldest"
        );

        insertUncertainReservation(
                ownerId,
                now.minusSeconds(40),
                "request-middle"
        );

        insertUncertainReservation(
                ownerId,
                now.minusSeconds(20),
                "request-newest"
        );

        var firstPage =
                reportingService.findUncertainReservations(0, 2);

        assertEquals(3, firstPage.getTotalElements());
        assertEquals(2, firstPage.getContent().size());
        assertEquals(2, firstPage.getTotalPages());

        UncertainAiUsageReservationResponse first =
                firstPage.getContent().get(0);

        assertEquals(oldestId, first.reservationId());
        assertEquals(ownerId, first.ownerId());
        assertEquals("OPENAI", first.provider());
        assertEquals("test-model", first.model());
        assertEquals("EMBEDDING", first.usageFamily());
        assertEquals(100L, first.reservedTokens());
        assertEquals("request-oldest", first.providerRequestId());
        assertTrue(first.uncertainDurationMillis() >= 60_000L);

        var secondPage =
                reportingService.findUncertainReservations(1, 2);

        assertEquals(3, secondPage.getTotalElements());
        assertEquals(1, secondPage.getContent().size());
        assertEquals(
                "request-newest",
                secondPage.getContent().get(0).providerRequestId()
        );
    }

    @Test
    void shouldRejectInvalidPaginationParameters() {

        assertThrows(
                IllegalArgumentException.class,
                () -> reportingService.findUncertainReservations(-1, 20)
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> reportingService.findUncertainReservations(0, 0)
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> reportingService.findUncertainReservations(0, 101)
        );
    }
    @Test
    void shouldCreatePartialIndexForUncertainReservations() {

        String indexDefinition = jdbcTemplate.queryForObject(
                """
                SELECT indexdef
                FROM pg_indexes
                WHERE schemaname = current_schema()
                  AND indexname = ?
                """,
                String.class,
                "idx_ai_usage_reservations_uncertain"
        );

        assertNotNull(indexDefinition);

        String normalized = indexDefinition.toLowerCase();

        assertTrue(normalized.contains("uncertain_at"));
        assertTrue(normalized.contains("status"));
        assertTrue(normalized.contains("where"));
        assertTrue(normalized.contains("uncertain"));
    }

}
